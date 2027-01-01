package org.aurora.borealium.mesh;

import org.aurora.borealium.api.BorealiumNative;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end JNI verification of {@link NeonQuadOptimizer} against the compiled libborealium_native.so
 * using synthetic Sodium 0.9.2 CompactChunkVertex (20-byte vertex / 80-byte quad) off-heap buffers.
 */
final class NeonQuadOptimizerTest {

    private static final int VERTEX_STRIDE = 20;
    private static final int QUAD_STRIDE = 80;
    private static final ValueLayout.OfInt INT_LE = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    private static final int FACING_POS_X = 0;
    private static final int FACING_POS_Y = 1;
    private static final int FACING_POS_Z = 2;
    private static final int FACING_NEG_X = 3;
    private static final int FACING_NEG_Y = 4;
    private static final int FACING_NEG_Z = 5;
    private static final int FACING_UNASSIGNED = 6;

    @BeforeAll
    static void loadNative() {
        assertTrue(BorealiumNative.ensureLoaded(),
                "libborealium_native.so must load cleanly in test environment");
        assertTrue(BorealiumNative.isAvailable());
    }

    /* ---- Exact Sodium 0.9.2 CompactChunkVertex encoder/decoder helpers ---- */

    private static int quantizePos(float pos) {
        return ((int) (((pos + 8.0f) / 32.0f) * 1048576.0f)) & 0xFFFFF;
    }

    private static float dequantizePos(int q) {
        return (q * (1.0f / 32768.0f)) - 8.0f;
    }

    private static int packPosHi(int qx, int qy, int qz) {
        return ((qx >>> 10) & 0x3FF)
                | (((qy >>> 10) & 0x3FF) << 10)
                | (((qz >>> 10) & 0x3FF) << 20);
    }

    private static int packPosLo(int qx, int qy, int qz) {
        return (qx & 0x3FF)
                | ((qy & 0x3FF) << 10)
                | ((qz & 0x3FF) << 20);
    }

    private static int unpackQx(int hi, int lo) {
        return ((hi & 0x3FF) << 10) | (lo & 0x3FF);
    }

    private static int unpackQy(int hi, int lo) {
        return (((hi >>> 10) & 0x3FF) << 10) | ((lo >>> 10) & 0x3FF);
    }

    private static int unpackQz(int hi, int lo) {
        return (((hi >>> 20) & 0x3FF) << 10) | ((lo >>> 20) & 0x3FF);
    }

    private static int packTex(int u16, int v16) {
        return (u16 & 0xFFFF) | ((v16 & 0xFFFF) << 16);
    }

    private static int packLightAndData(int blockLight, int skyLight, int material, int sectionIdx) {
        return (blockLight & 0xFF)
                | ((skyLight & 0xFF) << 8)
                | ((material & 0xFF) << 16)
                | ((sectionIdx & 0xFF) << 24);
    }

    private record Vertex(int posHi, int posLo, int color, int tex, int lightData) {
        static Vertex of(float x, float y, float z, int color, int tex, int lightData) {
            int qx = quantizePos(x);
            int qy = quantizePos(y);
            int qz = quantizePos(z);
            return new Vertex(packPosHi(qx, qy, qz), packPosLo(qx, qy, qz), color, tex, lightData);
        }

        int qx() { return unpackQx(posHi, posLo); }
        int qy() { return unpackQy(posHi, posLo); }
        int qz() { return unpackQz(posHi, posLo); }
    }

    private record Quad(Vertex v0, Vertex v1, Vertex v2, Vertex v3) {
        Quad rotated(int shift) {
            Vertex[] arr = { v0, v1, v2, v3 };
            return new Quad(arr[shift & 3], arr[(shift + 1) & 3], arr[(shift + 2) & 3], arr[(shift + 3) & 3]);
        }

        Quad reversed() {
            return new Quad(v3, v2, v1, v0);
        }

        long[] crossTriangle012() {
            long e1x = v1.qx() - v0.qx();
            long e1y = v1.qy() - v0.qy();
            long e1z = v1.qz() - v0.qz();
            long e2x = v2.qx() - v0.qx();
            long e2y = v2.qy() - v0.qy();
            long e2z = v2.qz() - v0.qz();
            return new long[] {
                    e1y * e2z - e1z * e2y,
                    e1z * e2x - e1x * e2z,
                    e1x * e2y - e1y * e2x
            };
        }

        int mortonKey() {
            int ax = (v0.qx() + v1.qx() + v2.qx() + v3.qx()) >>> 2;
            int ay = (v0.qy() + v1.qy() + v2.qy() + v3.qy()) >>> 2;
            int az = (v0.qz() + v1.qz() + v2.qz() + v3.qz()) >>> 2;
            int cx = Math.clamp((ax - 262144) >> 15, 0, 15);
            int cy = Math.clamp((ay - 262144) >> 15, 0, 15);
            int cz = Math.clamp((az - 262144) >> 15, 0, 15);
            int m = 0;
            for (int bit = 0; bit < 4; bit++) {
                m |= ((cx >> bit) & 1) << (3 * bit);
                m |= ((cy >> bit) & 1) << (3 * bit + 1);
                m |= ((cz >> bit) & 1) << (3 * bit + 2);
            }
            return m;
        }
    }

    /** Creates an axis-aligned unit quad on the given cardinal facing with outward normal winding. */
    private static Quad makeCardinalQuad(int facing, float w, float u0, float v0, float du, float dv,
                                         int color, int[] cornerTex4, int lightData) {
        float u1 = u0 + du;
        float v1 = v0 + dv;
        return switch (facing) {
            case FACING_POS_X -> new Quad(
                    Vertex.of(w, u0, v0, color, cornerTex4[0], lightData),
                    Vertex.of(w, u1, v0, color, cornerTex4[1], lightData),
                    Vertex.of(w, u1, v1, color, cornerTex4[2], lightData),
                    Vertex.of(w, u0, v1, color, cornerTex4[3], lightData));
            case FACING_NEG_X -> new Quad(
                    Vertex.of(w, u0, v0, color, cornerTex4[0], lightData),
                    Vertex.of(w, u0, v1, color, cornerTex4[3], lightData),
                    Vertex.of(w, u1, v1, color, cornerTex4[2], lightData),
                    Vertex.of(w, u1, v0, color, cornerTex4[1], lightData));
            case FACING_POS_Y -> new Quad(
                    Vertex.of(u0, w, v0, color, cornerTex4[0], lightData),
                    Vertex.of(u0, w, v1, color, cornerTex4[3], lightData),
                    Vertex.of(u1, w, v1, color, cornerTex4[2], lightData),
                    Vertex.of(u1, w, v0, color, cornerTex4[1], lightData));
            case FACING_NEG_Y -> new Quad(
                    Vertex.of(u0, w, v0, color, cornerTex4[0], lightData),
                    Vertex.of(u1, w, v0, color, cornerTex4[1], lightData),
                    Vertex.of(u1, w, v1, color, cornerTex4[2], lightData),
                    Vertex.of(u0, w, v1, color, cornerTex4[3], lightData));
            case FACING_POS_Z -> new Quad(
                    Vertex.of(u0, v0, w, color, cornerTex4[0], lightData),
                    Vertex.of(u1, v0, w, color, cornerTex4[1], lightData),
                    Vertex.of(u1, v1, w, color, cornerTex4[2], lightData),
                    Vertex.of(u0, v1, w, color, cornerTex4[3], lightData));
            case FACING_NEG_Z -> new Quad(
                    Vertex.of(u0, v0, w, color, cornerTex4[0], lightData),
                    Vertex.of(u0, v1, w, color, cornerTex4[3], lightData),
                    Vertex.of(u1, v1, w, color, cornerTex4[2], lightData),
                    Vertex.of(u1, v0, w, color, cornerTex4[1], lightData));
            default -> throw new IllegalArgumentException("Unexpected facing: " + facing);
        };
    }

    private static int[] constantTex(int tex) {
        return new int[] { tex, tex, tex, tex };
    }

    private static int[] texturedQuadUv(int u0, int v0, int u1, int v1) {
        return new int[] { packTex(u0, v0), packTex(u1, v0), packTex(u1, v1), packTex(u0, v1) };
    }

    private static void writeQuad(MemorySegment seg, int quadIndex, Quad q) {
        long base = (long) quadIndex * QUAD_STRIDE;
        Vertex[] vs = { q.v0, q.v1, q.v2, q.v3 };
        for (int i = 0; i < 4; i++) {
            long off = base + (long) i * VERTEX_STRIDE;
            seg.set(INT_LE, off, vs[i].posHi);
            seg.set(INT_LE, off + 4, vs[i].posLo);
            seg.set(INT_LE, off + 8, vs[i].color);
            seg.set(INT_LE, off + 12, vs[i].tex);
            seg.set(INT_LE, off + 16, vs[i].lightData);
        }
    }

    private static Quad readQuad(MemorySegment seg, int quadIndex) {
        long base = (long) quadIndex * QUAD_STRIDE;
        Vertex[] vs = new Vertex[4];
        for (int i = 0; i < 4; i++) {
            long off = base + (long) i * VERTEX_STRIDE;
            vs[i] = new Vertex(
                    seg.get(INT_LE, off),
                    seg.get(INT_LE, off + 4),
                    seg.get(INT_LE, off + 8),
                    seg.get(INT_LE, off + 12),
                    seg.get(INT_LE, off + 16)
            );
        }
        return new Quad(vs[0], vs[1], vs[2], vs[3]);
    }

    private static int[] pairedSegments(int[][] countAndFacingPairs) {
        int[] segs = new int[14];
        for (int i = 0; i < 7; i++) {
            segs[i * 2] = countAndFacingPairs[i][0];
            segs[i * 2 + 1] = countAndFacingPairs[i][1];
        }
        return segs;
    }

    /* ---- Unit Tests ---- */

    @Test
    void nativeNeonFlagMatchesArchitecture() {
        String arch = System.getProperty("os.arch", "").toLowerCase();
        boolean expectNeon = arch.contains("aarch64") || arch.contains("arm64");
        assertEquals(expectNeon, NeonQuadOptimizer.nativeIsNeonEnabled());
    }

    @Test
    void preservesNormalQuadsBitForBitAcrossAllSevenSlicesPairedFormat() {
        int color = 0xFFCCBBAA;
        int light = packLightAndData(240, 240, 7, 13);
        int[] uv = texturedQuadUv(100, 200, 300, 400);

        // Mimic Sodium's reordered slice order: UNASSIGNED first, then POS_Y, POS_X, POS_Z, NEG_X, NEG_Y, NEG_Z
        int[] order = {
                FACING_UNASSIGNED, FACING_POS_Y, FACING_POS_X, FACING_POS_Z,
                FACING_NEG_X, FACING_NEG_Y, FACING_NEG_Z
        };
        List<Quad> original = new ArrayList<>();
        int[] segs = new int[14];
        for (int s = 0; s < 7; s++) {
            int f = order[s];
            Quad q = (f == FACING_UNASSIGNED)
                    ? new Quad(
                            Vertex.of(1.0f, 1.0f, 1.0f, color, uv[0], light),
                            Vertex.of(2.0f, 1.5f, 1.0f, color, uv[1], light),
                            Vertex.of(2.0f, 2.5f, 2.0f, color, uv[2], light),
                            Vertex.of(1.0f, 2.0f, 2.0f, color, uv[3], light))
                    : makeCardinalQuad(f, 3.0f + s, 1.0f, 2.0f, 1.0f, 1.0f, color + s, uv, light);
            original.add(q);
            segs[s * 2] = 4;
            segs[s * 2 + 1] = f;
        }

        try (Arena arena = Arena.ofConfined()) {
            MemorySegment buf = arena.allocate((long) original.size() * QUAD_STRIDE);
            for (int i = 0; i < original.size(); i++) {
                writeQuad(buf, i, original.get(i));
            }
            float[] bounds = new float[6];
            int[] stats = new int[4];
            int rc = NeonQuadOptimizer.nativeOptimizeMesh(
                    buf.address(), (int) buf.byteSize(), segs,
                    NeonQuadOptimizer.DEFAULT_NON_TRANSLUCENT_FLAGS, bounds, stats);
            assertEquals(0, rc);
            assertEquals(7, stats[NeonQuadOptimizer.STAT_QUADS_BEFORE]);
            assertEquals(7, stats[NeonQuadOptimizer.STAT_QUADS_AFTER]);
            assertEquals(0, stats[NeonQuadOptimizer.STAT_QUADS_MERGED]);
            assertEquals(0, stats[NeonQuadOptimizer.STAT_QUADS_CULLED]);

            for (int s = 0; s < 7; s++) {
                assertEquals(4, segs[s * 2]);
                assertEquals(order[s], segs[s * 2 + 1]);
                assertEquals(original.get(s), readQuad(buf, s), "Bit-for-bit mismatch at slice " + s);
            }
        }
    }

    @Test
    void supportsFlatSevenSegmentFormat() {
        int light = packLightAndData(200, 200, 1, 0);
        int[] uv = texturedQuadUv(10, 20, 30, 40);
        Quad q0 = makeCardinalQuad(FACING_POS_X, 2.0f, 0.0f, 0.0f, 1.0f, 1.0f, 0xFFFFFFFF, uv, light);
        Quad q1 = makeCardinalQuad(FACING_POS_Y, 4.0f, 1.0f, 1.0f, 1.0f, 1.0f, 0xFF00FF00, uv, light);

        int[] flatSegs = { 4, 4, 0, 0, 0, 0, 0 };
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment buf = arena.allocate(2L * QUAD_STRIDE);
            writeQuad(buf, 0, q0);
            writeQuad(buf, 1, q1);
            float[] bounds = new float[6];
            int[] stats = new int[4];
            int rc = NeonQuadOptimizer.nativeOptimizeMesh(
                    buf.address(), (int) buf.byteSize(), flatSegs,
                    NeonQuadOptimizer.DEFAULT_NON_TRANSLUCENT_FLAGS, bounds, stats);
            assertEquals(0, rc);
            assertEquals(2, stats[NeonQuadOptimizer.STAT_QUADS_AFTER]);
            assertEquals(q0, readQuad(buf, 0));
            assertEquals(q1, readQuad(buf, 1));
        }
    }

    @Test
    void cullsDegenerateQuadsButPreservesValidTrianglesAsQuads() {
        int c = 0xFFFFFFFF;
        int tex = packTex(500, 500);
        int light = packLightAndData(240, 240, 0, 0);

        // 1. Collapsed point (all 4 identical) -> DEGENERATE
        Vertex p = Vertex.of(15.0f, 15.0f, 15.0f, c, tex, light);
        Quad collapsedPoint = new Quad(p, p, p, p);

        // 2. Collinear line along X -> DEGENERATE
        Quad collinear = new Quad(
                Vertex.of(0.0f, 1.0f, 2.0f, c, tex, light),
                Vertex.of(1.0f, 1.0f, 2.0f, c, tex, light),
                Vertex.of(2.0f, 1.0f, 2.0f, c, tex, light),
                Vertex.of(3.0f, 1.0f, 2.0f, c, tex, light));

        // 3. Folded zero-area quad (v0==v2, v1==v3) -> DEGENERATE
        Vertex a = Vertex.of(0.0f, 0.0f, 0.0f, c, tex, light);
        Vertex b = Vertex.of(4.0f, 4.0f, 4.0f, c, tex, light);
        Quad folded = new Quad(a, b, a, b);

        // 4. Valid triangle encoded as quad (v2 == v3, non-collinear v0,v1,v2) -> MUST SURVIVE
        Vertex t0 = Vertex.of(2.0f, 2.0f, 2.0f, c, tex, light);
        Vertex t1 = Vertex.of(4.0f, 2.0f, 2.0f, c, tex, light);
        Vertex t2 = Vertex.of(2.0f, 4.0f, 2.0f, c, tex, light);
        Quad validTriQuad = new Quad(t0, t1, t2, t2);

        // 5. Valid triangle encoded as quad where v0 == v1 (triangle 1 is zero, triangle 2 is nonzero!) -> MUST SURVIVE
        Vertex u0 = Vertex.of(3.0f, 3.0f, 3.0f, c, tex, light);
        Vertex u2 = Vertex.of(5.0f, 3.0f, 3.0f, c, tex, light);
        Vertex u3 = Vertex.of(3.0f, 5.0f, 3.0f, c, tex, light);
        Quad validTriQuad2 = new Quad(u0, u0, u2, u3);

        // 6. Normal quad -> MUST SURVIVE
        Quad normal = makeCardinalQuad(FACING_POS_Y, 3.0f, 2.0f, 2.0f, 2.0f, 2.0f, c, constantTex(tex), light);

        List<Quad> input = List.of(collapsedPoint, validTriQuad, collinear, folded, validTriQuad2, normal);
        int[] segs = pairedSegments(new int[][] {
                { input.size() * 4, FACING_POS_Y }, { 0, 0 }, { 0, 2 }, { 0, 3 }, { 0, 4 }, { 0, 5 }, { 0, 6 }
        });

        try (Arena arena = Arena.ofConfined()) {
            MemorySegment buf = arena.allocate((long) input.size() * QUAD_STRIDE);
            for (int i = 0; i < input.size(); i++) {
                writeQuad(buf, i, input.get(i));
            }
            float[] bounds = new float[6];
            int[] stats = new int[4];
            int rc = NeonQuadOptimizer.nativeOptimizeMesh(
                    buf.address(), (int) buf.byteSize(), segs,
                    NeonQuadOptimizer.OPT_DEDUP_DEGEN | NeonQuadOptimizer.OPT_TIGHT_AABB,
                    bounds, stats);
            assertEquals(0, rc);
            assertEquals(6, stats[NeonQuadOptimizer.STAT_QUADS_BEFORE]);
            assertEquals(3, stats[NeonQuadOptimizer.STAT_QUADS_AFTER]);
            assertEquals(3, stats[NeonQuadOptimizer.STAT_QUADS_CULLED]);
            assertEquals(12, segs[0]);

            assertEquals(validTriQuad, readQuad(buf, 0));
            assertEquals(validTriQuad2, readQuad(buf, 1));
            assertEquals(normal, readQuad(buf, 2));

            // Collapsed outlier at (15,15,15) MUST NOT inflate tight AABB!
            assertEquals(2.0f, bounds[0], 1e-4f);
            assertEquals(2.0f, bounds[1], 1e-4f);
            assertEquals(2.0f, bounds[2], 1e-4f);
            assertEquals(5.0f, bounds[3], 1e-4f);
            assertEquals(5.0f, bounds[4], 1e-4f);
            assertEquals(4.0f, bounds[5], 1e-4f);
        }
    }

    @Test
    void cullsExactAndCyclicRotatedDuplicatesWhilePreservingOppositeWindingAndDiffAttrs() {
        int light = packLightAndData(120, 240, 2, 5);
        int[] uv = texturedQuadUv(16, 16, 32, 32);

        Quad base = makeCardinalQuad(FACING_POS_Z, 5.0f, 1.0f, 1.0f, 1.0f, 1.0f, 0xFF112233, uv, light);
        Quad exactDup = base;
        Quad rot1 = base.rotated(1);
        Quad rot2 = base.rotated(2);
        Quad rot3 = base.rotated(3);
        Quad oppositeWinding = base.reversed(); // Back-face: NOT a duplicate!
        Quad diffColor = makeCardinalQuad(FACING_POS_Z, 5.0f, 1.0f, 1.0f, 1.0f, 1.0f, 0xFF445566, uv, light);
        Quad diffLight = makeCardinalQuad(FACING_POS_Z, 5.0f, 1.0f, 1.0f, 1.0f, 1.0f, 0xFF112233, uv, light + 1);

        // Put all 8 in slice 0 (UNASSIGNED), plus one copy of `base` in slice 1 (POS_Z) to confirm cross-slice independence
        List<Quad> slice0 = List.of(base, exactDup, rot1, rot2, rot3, oppositeWinding, diffColor, diffLight);
        int[] segs = pairedSegments(new int[][] {
                { slice0.size() * 4, FACING_UNASSIGNED },
                { 4, FACING_POS_Z },
                { 0, 0 }, { 0, 1 }, { 0, 3 }, { 0, 4 }, { 0, 5 }
        });

        try (Arena arena = Arena.ofConfined()) {
            MemorySegment buf = arena.allocate((long) (slice0.size() + 1) * QUAD_STRIDE);
            for (int i = 0; i < slice0.size(); i++) {
                writeQuad(buf, i, slice0.get(i));
            }
            writeQuad(buf, slice0.size(), base);

            float[] bounds = new float[6];
            int[] stats = new int[4];
            int rc = NeonQuadOptimizer.nativeOptimizeMesh(
                    buf.address(), (int) buf.byteSize(), segs,
                    NeonQuadOptimizer.OPT_DEDUP_DEGEN | NeonQuadOptimizer.OPT_TIGHT_AABB,
                    bounds, stats);
            assertEquals(0, rc);
            assertEquals(9, stats[NeonQuadOptimizer.STAT_QUADS_BEFORE]);
            assertEquals(5, stats[NeonQuadOptimizer.STAT_QUADS_AFTER]);
            assertEquals(4, stats[NeonQuadOptimizer.STAT_QUADS_CULLED]);

            assertEquals(16, segs[0]); // 4 survivors in slice 0
            assertEquals(4, segs[2]);  // 1 survivor in slice 1 (compacted tightly at quad index 4!)
            assertEquals(base, readQuad(buf, 0));
            assertEquals(oppositeWinding, readQuad(buf, 1));
            assertEquals(diffColor, readQuad(buf, 2));
            assertEquals(diffLight, readQuad(buf, 3));
            assertEquals(base, readQuad(buf, 4));
        }
    }

    @Test
    void tightAabbAccuracyIncludingExtendedLocalRange() {
        int c = 0xFFFFFFFF;
        int[] uv = constantTex(packTex(64, 64));
        int light = packLightAndData(240, 240, 0, 0);

        Quad q1 = makeCardinalQuad(FACING_POS_Y, -1.5f, -2.25f, 0.125f, 1.0f, 1.0f, c, uv, light);
        Quad q2 = makeCardinalQuad(FACING_POS_Y, 17.25f, 14.5f, 15.75f, 1.5f, 0.75f, c, uv, light);

        int[] segs = pairedSegments(new int[][] {
                { 8, FACING_POS_Y }, { 0, 0 }, { 0, 2 }, { 0, 3 }, { 0, 4 }, { 0, 5 }, { 0, 6 }
        });

        try (Arena arena = Arena.ofConfined()) {
            MemorySegment buf = arena.allocate(2L * QUAD_STRIDE);
            writeQuad(buf, 0, q1);
            writeQuad(buf, 1, q2);
            float[] bounds = new float[6];
            int[] stats = new int[4];
            assertEquals(0, NeonQuadOptimizer.nativeOptimizeMesh(
                    buf.address(), (int) buf.byteSize(), segs,
                    NeonQuadOptimizer.OPT_TIGHT_AABB, bounds, stats));

            assertEquals(-2.25f, bounds[0], 1.0f / 32768.0f);
            assertEquals(-1.5f,  bounds[1], 1.0f / 32768.0f);
            assertEquals(0.125f, bounds[2], 1.0f / 32768.0f);
            assertEquals(16.0f,  bounds[3], 1.0f / 32768.0f);
            assertEquals(17.25f, bounds[4], 1.0f / 32768.0f);
            assertEquals(16.5f,  bounds[5], 1.0f / 32768.0f);
        }
    }

    @Test
    void spatialOrderingPreservesExactQuadMultisetAndSortsAboveThreshold() {
        int light = packLightAndData(240, 240, 3, 2);
        int[] uv = texturedQuadUv(10, 10, 20, 20);
        Random rng = new Random(1337L);

        // 1) Below threshold (< 32 quads): order must remain unchanged
        List<Quad> small = new ArrayList<>();
        for (int i = 15; i >= 0; i--) {
            small.add(makeCardinalQuad(FACING_POS_Y, i, i, i, 0.5f, 0.5f, 0xFF000000 | i, uv, light));
        }
        int[] smallSegs = pairedSegments(new int[][] {
                { small.size() * 4, FACING_POS_Y }, { 0, 0 }, { 0, 2 }, { 0, 3 }, { 0, 4 }, { 0, 5 }, { 0, 6 }
        });
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment buf = arena.allocate((long) small.size() * QUAD_STRIDE);
            for (int i = 0; i < small.size(); i++) writeQuad(buf, i, small.get(i));
            assertEquals(0, NeonQuadOptimizer.nativeOptimizeMesh(
                    buf.address(), (int) buf.byteSize(), smallSegs,
                    NeonQuadOptimizer.OPT_SPATIAL_ORDER, null, null));
            for (int i = 0; i < small.size(); i++) {
                assertEquals(small.get(i), readQuad(buf, i), "Below-threshold slice should not be reordered");
            }
        }

        // 2) Above threshold (>= 32 quads): 256 shuffled quads -> Morton keys monotonically non-decreasing
        //    and exact 80-byte quad multiset preserved!
        List<Quad> large = new ArrayList<>();
        for (int x = 0; x < 16; x += 2) {
            for (int y = 0; y < 16; y += 4) {
                for (int z = 0; z < 16; z += 2) {
                    int color = 0xFF000000 | (x << 16) | (y << 8) | z;
                    large.add(makeCardinalQuad(FACING_POS_Y, y + 0.5f, x, z, 0.75f, 0.75f, color, uv, light));
                }
            }
        }
        assertEquals(256, large.size());
        Collections.shuffle(large, rng);

        Map<Quad, Integer> expectedMultiset = new HashMap<>();
        for (Quad q : large) expectedMultiset.merge(q, 1, Integer::sum);

        int[] largeSegs = pairedSegments(new int[][] {
                { large.size() * 4, FACING_POS_Y }, { 0, 0 }, { 0, 2 }, { 0, 3 }, { 0, 4 }, { 0, 5 }, { 0, 6 }
        });

        try (Arena arena = Arena.ofConfined()) {
            MemorySegment buf = arena.allocate((long) large.size() * QUAD_STRIDE);
            for (int i = 0; i < large.size(); i++) writeQuad(buf, i, large.get(i));

            float[] bounds = new float[6];
            int[] stats = new int[4];
            assertEquals(0, NeonQuadOptimizer.nativeOptimizeMesh(
                    buf.address(), (int) buf.byteSize(), largeSegs,
                    NeonQuadOptimizer.DEFAULT_NON_TRANSLUCENT_FLAGS, bounds, stats));
            assertEquals(256, stats[NeonQuadOptimizer.STAT_QUADS_AFTER]);

            Map<Quad, Integer> actualMultiset = new HashMap<>();
            int prevMorton = -1;
            for (int i = 0; i < large.size(); i++) {
                Quad q = readQuad(buf, i);
                int mk = q.mortonKey();
                assertTrue(mk >= prevMorton,
                        "Morton order violated at idx " + i + ": " + mk + " < " + prevMorton);
                prevMorton = mk;
                actualMultiset.merge(q, 1, Integer::sum);
            }
            assertEquals(expectedMultiset, actualMultiset, "Spatial sort must preserve exact quad multiset");
        }
    }

    @Test
    void greedyMergeLosslessConstantUvMergesAllSixCardinalFacingsAndPreservesWinding() {
        int color = 0xFF33AA55;
        int tex = packTex(1234, 5678);
        int light = packLightAndData(240, 240, 1, 7);

        for (int facing = FACING_POS_X; facing <= FACING_NEG_Z; facing++) {
            List<Quad> grid = new ArrayList<>();
            for (int u = 0; u < 4; u++) {
                for (int v = 0; v < 4; v++) {
                    grid.add(makeCardinalQuad(facing, 6.0f, u, v, 1.0f, 1.0f, color, constantTex(tex), light));
                }
            }
            long[] expectedCross = grid.get(0).crossTriangle012();
            Collections.shuffle(grid, new Random(100L + facing));

            int[] segs = pairedSegments(new int[][] {
                    { grid.size() * 4, facing },
                    { 0, 0 }, { 0, 1 }, { 0, 2 }, { 0, 3 }, { 0, 4 }, { 0, 5 }
            });

            try (Arena arena = Arena.ofConfined()) {
                MemorySegment buf = arena.allocate((long) grid.size() * QUAD_STRIDE);
                for (int i = 0; i < grid.size(); i++) writeQuad(buf, i, grid.get(i));

                float[] bounds = new float[6];
                int[] stats = new int[4];
                int flags = NeonQuadOptimizer.DEFAULT_NON_TRANSLUCENT_FLAGS | NeonQuadOptimizer.OPT_GREEDY_MERGE;
                assertEquals(0, NeonQuadOptimizer.nativeOptimizeMesh(
                        buf.address(), (int) buf.byteSize(), segs, flags, bounds, stats));

                assertEquals(16, stats[NeonQuadOptimizer.STAT_QUADS_BEFORE], "facing=" + facing);
                assertEquals(1, stats[NeonQuadOptimizer.STAT_QUADS_AFTER], "facing=" + facing);
                assertEquals(15, stats[NeonQuadOptimizer.STAT_QUADS_MERGED], "facing=" + facing);
                assertEquals(4, segs[0], "facing=" + facing);
                assertEquals(facing, segs[1], "facing=" + facing);

                Quad merged = readQuad(buf, 0);
                // Check exact normal direction (winding preserved!) and 16x larger area!
                long[] mergedCross = merged.crossTriangle012();
                assertEquals(expectedCross[0] * 16L, mergedCross[0], "X normal/area mismatch for facing=" + facing);
                assertEquals(expectedCross[1] * 16L, mergedCross[1], "Y normal/area mismatch for facing=" + facing);
                assertEquals(expectedCross[2] * 16L, mergedCross[2], "Z normal/area mismatch for facing=" + facing);

                // Check uniform attributes preserved
                for (Vertex v : List.of(merged.v0, merged.v1, merged.v2, merged.v3)) {
                    assertEquals(color, v.color);
                    assertEquals(tex, v.tex);
                    assertEquals(light, v.lightData);
                }
            }
        }
    }

    @Test
    void greedyMergeStrictModeNeverMergesTexturedOrMismatchedOrUnassignedOrSloped() {
        int light = packLightAndData(240, 240, 0, 0);
        int constTex = packTex(100, 100);
        int[] varyingUv = texturedQuadUv(100, 100, 200, 200);

        // 1) Textured (non-constant UV) adjacent quads -> MUST NOT merge in lossless mode
        Quad t0 = makeCardinalQuad(FACING_POS_Y, 2.0f, 0.0f, 0.0f, 1.0f, 1.0f, 0xFFFFFFFF, varyingUv, light);
        Quad t1 = makeCardinalQuad(FACING_POS_Y, 2.0f, 1.0f, 0.0f, 1.0f, 1.0f, 0xFFFFFFFF, varyingUv, light);

        // 2) Constant UV but different colors -> MUST NOT merge
        Quad c0 = makeCardinalQuad(FACING_POS_Y, 4.0f, 0.0f, 0.0f, 1.0f, 1.0f, 0xFF111111, constantTex(constTex), light);
        Quad c1 = makeCardinalQuad(FACING_POS_Y, 4.0f, 1.0f, 0.0f, 1.0f, 1.0f, 0xFF222222, constantTex(constTex), light);

        // 3) Constant UV but different light -> MUST NOT merge
        Quad l0 = makeCardinalQuad(FACING_POS_Y, 6.0f, 0.0f, 0.0f, 1.0f, 1.0f, 0xFFFFFFFF, constantTex(constTex), light);
        Quad l1 = makeCardinalQuad(FACING_POS_Y, 6.0f, 1.0f, 0.0f, 1.0f, 1.0f, 0xFFFFFFFF, constantTex(constTex), light + 16);

        // 4) Sloped quad -> MUST NOT merge, bit-for-bit preserved
        Quad sloped = new Quad(
                Vertex.of(0.0f, 8.0f, 0.0f, 0xFFFFFFFF, constTex, light),
                Vertex.of(1.0f, 8.5f, 0.0f, 0xFFFFFFFF, constTex, light),
                Vertex.of(1.0f, 8.5f, 1.0f, 0xFFFFFFFF, constTex, light),
                Vertex.of(0.0f, 8.0f, 1.0f, 0xFFFFFFFF, constTex, light));

        // 5) UNASSIGNED slice coplanar constant-UV grid -> NEVER greedy merged!
        Quad u0 = makeCardinalQuad(FACING_POS_Y, 10.0f, 0.0f, 0.0f, 1.0f, 1.0f, 0xFFFFFFFF, constantTex(constTex), light);
        Quad u1 = makeCardinalQuad(FACING_POS_Y, 10.0f, 1.0f, 0.0f, 1.0f, 1.0f, 0xFFFFFFFF, constantTex(constTex), light);

        List<Quad> posY = List.of(t0, t1, c0, c1, l0, l1, sloped);
        List<Quad> unassigned = List.of(u0, u1);
        int[] segs = pairedSegments(new int[][] {
                { posY.size() * 4, FACING_POS_Y },
                { unassigned.size() * 4, FACING_UNASSIGNED },
                { 0, 0 }, { 0, 2 }, { 0, 3 }, { 0, 4 }, { 0, 5 }
        });

        try (Arena arena = Arena.ofConfined()) {
            MemorySegment buf = arena.allocate((long) (posY.size() + unassigned.size()) * QUAD_STRIDE);
            for (int i = 0; i < posY.size(); i++) writeQuad(buf, i, posY.get(i));
            for (int i = 0; i < unassigned.size(); i++) writeQuad(buf, posY.size() + i, unassigned.get(i));

            int[] stats = new int[4];
            int flags = NeonQuadOptimizer.DEFAULT_NON_TRANSLUCENT_FLAGS | NeonQuadOptimizer.OPT_GREEDY_MERGE;
            assertEquals(0, NeonQuadOptimizer.nativeOptimizeMesh(
                    buf.address(), (int) buf.byteSize(), segs, flags, null, stats));

            assertEquals(9, stats[NeonQuadOptimizer.STAT_QUADS_BEFORE]);
            assertEquals(9, stats[NeonQuadOptimizer.STAT_QUADS_AFTER]);
            assertEquals(0, stats[NeonQuadOptimizer.STAT_QUADS_MERGED]);
            assertEquals(sloped, readQuad(buf, 6));
        }
    }

    @Test
    void greedyMergeTileWrapOptInMergesIdenticalCornerUvs() {
        int light = packLightAndData(240, 240, 0, 0);
        int[] uvA = texturedQuadUv(100, 100, 200, 200);
        int[] uvB = texturedQuadUv(300, 300, 400, 400);

        Quad a0 = makeCardinalQuad(FACING_POS_Z, 3.0f, 0.0f, 0.0f, 1.0f, 1.0f, 0xFFFFFFFF, uvA, light);
        Quad a1 = makeCardinalQuad(FACING_POS_Z, 3.0f, 1.0f, 0.0f, 1.0f, 1.0f, 0xFFFFFFFF, uvA, light);
        Quad b0 = makeCardinalQuad(FACING_POS_Z, 3.0f, 2.0f, 0.0f, 1.0f, 1.0f, 0xFFFFFFFF, uvB, light);

        int[] segs = pairedSegments(new int[][] {
                { 12, FACING_POS_Z }, { 0, 0 }, { 0, 1 }, { 0, 3 }, { 0, 4 }, { 0, 5 }, { 0, 6 }
        });

        try (Arena arena = Arena.ofConfined()) {
            MemorySegment buf = arena.allocate(3L * QUAD_STRIDE);
            writeQuad(buf, 0, a0);
            writeQuad(buf, 1, a1);
            writeQuad(buf, 2, b0);

            int[] stats = new int[4];
            int flags = NeonQuadOptimizer.OPT_DEDUP_DEGEN
                    | NeonQuadOptimizer.OPT_TIGHT_AABB
                    | NeonQuadOptimizer.OPT_GREEDY_TILEWRAP;
            assertEquals(0, NeonQuadOptimizer.nativeOptimizeMesh(
                    buf.address(), (int) buf.byteSize(), segs, flags, null, stats));

            assertEquals(3, stats[NeonQuadOptimizer.STAT_QUADS_BEFORE]);
            assertEquals(2, stats[NeonQuadOptimizer.STAT_QUADS_AFTER]);
            assertEquals(1, stats[NeonQuadOptimizer.STAT_QUADS_MERGED]);
            assertEquals(8, segs[0]);
        }
    }

    @Test
    void boundsOnlyModeNeverMutatesTranslucentBufferOrSegments() {
        int c = 0x80FFFFFF;
        int tex = packTex(64, 64);
        int light = packLightAndData(240, 240, 0, 0);

        // Include duplicates, a degenerate quad, and 40 out-of-order quads: none may be touched!
        List<Quad> quads = new ArrayList<>();
        for (int i = 39; i >= 0; i--) {
            float x = (i % 15);
            float z = (i / 15);
            quads.add(makeCardinalQuad(FACING_POS_Y, 5.0f, x, z, 1.0f, 1.0f, c, constantTex(tex), light));
        }
        // Add an exact duplicate and a degenerate quad
        quads.add(quads.get(0));
        Vertex d = Vertex.of(1.0f, 5.0f, 1.0f, c, tex, light);
        quads.add(new Quad(d, d, d, d));

        int[] segs = pairedSegments(new int[][] {
                { quads.size() * 4, FACING_UNASSIGNED },
                { 0, 0 }, { 0, 1 }, { 0, 2 }, { 0, 3 }, { 0, 4 }, { 0, 5 }
        });
        int[] segsCopy = Arrays.copyOf(segs, segs.length);

        try (Arena arena = Arena.ofConfined()) {
            MemorySegment buf = arena.allocate((long) quads.size() * QUAD_STRIDE);
            for (int i = 0; i < quads.size(); i++) writeQuad(buf, i, quads.get(i));
            byte[] beforeBytes = buf.toArray(ValueLayout.JAVA_BYTE);

            float[] bounds = new float[6];
            int[] stats = new int[4];
            assertEquals(0, NeonQuadOptimizer.nativeOptimizeMesh(
                    buf.address(), (int) buf.byteSize(), segs,
                    NeonQuadOptimizer.OPT_BOUNDS_ONLY, bounds, stats));

            assertArrayEquals(beforeBytes, buf.toArray(ValueLayout.JAVA_BYTE),
                    "OPT_BOUNDS_ONLY must NEVER modify vertex bytes");
            assertArrayEquals(segsCopy, segs,
                    "OPT_BOUNDS_ONLY must NEVER modify vertexSegments");
            assertEquals(quads.size(), stats[NeonQuadOptimizer.STAT_QUADS_BEFORE]);
            assertEquals(quads.size(), stats[NeonQuadOptimizer.STAT_QUADS_AFTER]);
            assertEquals(0.0f, bounds[0], 1e-4f);
            assertEquals(5.0f, bounds[1], 1e-4f);
            assertEquals(0.0f, bounds[2], 1e-4f);
            assertEquals(15.0f, bounds[3], 1e-4f);
            assertEquals(5.0f, bounds[4], 1e-4f);
            assertEquals(3.0f, bounds[5], 1e-4f);
        }
    }

    @Test
    void handlesEmptyAllDegenerateHugeSectionsAndInvalidArguments() {
        // 1) Empty section
        int[] emptySegs = pairedSegments(new int[][] {
                { 0, 6 }, { 0, 0 }, { 0, 1 }, { 0, 2 }, { 0, 3 }, { 0, 4 }, { 0, 5 }
        });
        float[] bounds = new float[6];
        int[] stats = new int[4];
        assertEquals(0, NeonQuadOptimizer.nativeOptimizeMesh(
                0L, 0, emptySegs, NeonQuadOptimizer.DEFAULT_NON_TRANSLUCENT_FLAGS, bounds, stats));
        assertEquals(0, stats[NeonQuadOptimizer.STAT_QUADS_BEFORE]);
        assertEquals(0, stats[NeonQuadOptimizer.STAT_QUADS_AFTER]);

        // 2) All degenerate section
        int light = packLightAndData(240, 240, 0, 0);
        Vertex p = Vertex.of(3.0f, 3.0f, 3.0f, 0xFFFFFFFF, packTex(1, 1), light);
        Quad deg = new Quad(p, p, p, p);
        int[] degSegs = pairedSegments(new int[][] {
                { 16, FACING_POS_X }, { 8, FACING_POS_Y }, { 0, 2 }, { 0, 3 }, { 0, 4 }, { 0, 5 }, { 0, 6 }
        });
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment buf = arena.allocate(6L * QUAD_STRIDE);
            for (int i = 0; i < 6; i++) writeQuad(buf, i, deg);
            assertEquals(0, NeonQuadOptimizer.nativeOptimizeMesh(
                    buf.address(), (int) buf.byteSize(), degSegs,
                    NeonQuadOptimizer.DEFAULT_NON_TRANSLUCENT_FLAGS, bounds, stats));
            assertEquals(6, stats[NeonQuadOptimizer.STAT_QUADS_BEFORE]);
            assertEquals(0, stats[NeonQuadOptimizer.STAT_QUADS_AFTER]);
            assertEquals(6, stats[NeonQuadOptimizer.STAT_QUADS_CULLED]);
            assertEquals(0, degSegs[0]);
            assertEquals(0, degSegs[2]);
        }

        // 3) Invalid arguments rejected cleanly
        assertTrue(NeonQuadOptimizer.nativeOptimizeMesh(0L, 0, new int[5], 1, null, null) < 0);
        assertTrue(NeonQuadOptimizer.nativeOptimizeMesh(0L, 0, null, 1, null, null) < 0);
        int[] badMult = pairedSegments(new int[][] {
                { 3, 0 }, { 0, 1 }, { 0, 2 }, { 0, 3 }, { 0, 4 }, { 0, 5 }, { 0, 6 }
        });
        assertTrue(NeonQuadOptimizer.nativeOptimizeMesh(0L, 1000, badMult, 1, null, null) < 0);
        int[] tooLarge = pairedSegments(new int[][] {
                { 40, 0 }, { 0, 1 }, { 0, 2 }, { 0, 3 }, { 0, 4 }, { 0, 5 }, { 0, 6 }
        });
        assertTrue(NeonQuadOptimizer.nativeOptimizeMesh(1L, 100, tooLarge, 1, null, null) < 0);

        // 4) Huge section (6,000+ quads across all 7 slices: exercises heap hash table, radix sort, greedy merge)
        List<List<Quad>> slices = new ArrayList<>();
        for (int f = 0; f < 7; f++) slices.add(new ArrayList<>());

        int constTex = packTex(77, 88);
        // Add 16x16 mergeable flat floor on POS_Y (256 quads -> 1 quad) + 50 duplicates + 20 degenerates
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                slices.get(FACING_POS_Y).add(
                        makeCardinalQuad(FACING_POS_Y, 0.0f, x, z, 1.0f, 1.0f, 0xFF888888, constantTex(constTex), light));
            }
        }
        for (int i = 0; i < 50; i++) slices.get(FACING_POS_Y).add(slices.get(FACING_POS_Y).get(i).rotated(i & 3));
        for (int i = 0; i < 20; i++) slices.get(FACING_POS_Y).add(deg);

        // Add 900 distinct textured quads to each of the 6 other slices (5,400 quads)
        Random rng = new Random(999L);
        for (int f = 0; f < 7; f++) {
            if (f == FACING_POS_Y) continue;
            for (int i = 0; i < 900; i++) {
                int x = i % 15;
                int y = (i / 15) % 15;
                int z = (i / 225) + 1;
                int[] uv = texturedQuadUv(10 + (i & 63), 10, 80 + (i & 63), 80);
                int fEff = (f == FACING_UNASSIGNED) ? FACING_POS_X : f;
                slices.get(f).add(makeCardinalQuad(fEff, z + (i * 0.001f), x, y, 0.5f, 0.5f, 0xFF000000 | i, uv, light));
            }
            Collections.shuffle(slices.get(f), rng);
        }

        int totalQuads = slices.stream().mapToInt(List::size).sum();
        assertTrue(totalQuads > 5700);
        int[] hugeSegs = new int[14];
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment buf = arena.allocate((long) totalQuads * QUAD_STRIDE);
            int idx = 0;
            for (int f = 0; f < 7; f++) {
                hugeSegs[f * 2] = slices.get(f).size() * 4;
                hugeSegs[f * 2 + 1] = f;
                for (Quad q : slices.get(f)) {
                    writeQuad(buf, idx++, q);
                }
            }

            int flags = NeonQuadOptimizer.DEFAULT_NON_TRANSLUCENT_FLAGS | NeonQuadOptimizer.OPT_GREEDY_MERGE;
            assertEquals(0, NeonQuadOptimizer.nativeOptimizeMesh(
                    buf.address(), (int) buf.byteSize(), hugeSegs, flags, bounds, stats));

            assertEquals(totalQuads, stats[NeonQuadOptimizer.STAT_QUADS_BEFORE]);
            assertEquals(70, stats[NeonQuadOptimizer.STAT_QUADS_CULLED]);
            assertEquals(255, stats[NeonQuadOptimizer.STAT_QUADS_MERGED]);
            assertEquals(totalQuads - 70 - 255, stats[NeonQuadOptimizer.STAT_QUADS_AFTER]);
            assertEquals(4, hugeSegs[FACING_POS_Y * 2]); // 256 -> 1 merged floor quad!

            // Verify every surviving slice >= 32 quads is Morton-sorted
            int offset = 0;
            for (int f = 0; f < 7; f++) {
                int qc = hugeSegs[f * 2] / 4;
                if (qc >= 32) {
                    int prev = -1;
                    for (int i = 0; i < qc; i++) {
                        int mk = readQuad(buf, offset + i).mortonKey();
                        assertTrue(mk >= prev, "Slice " + f + " not Morton-sorted at " + i);
                        prev = mk;
                    }
                }
                offset += qc;
            }
            assertEquals(stats[NeonQuadOptimizer.STAT_QUADS_AFTER], offset);
        }
    }

    @Test
    void adversarialContrastingWorkloadTexturedNonMergeableQuads() {
        /* Worst-case contrasting workload for greedy merge + dedup + spatial order:
         * 4,096 distinct textured quads with greedy merging enabled -> zero false merges,
         * zero dropped quads, exact multiset preserved. */
        int count = 4096;
        int light = packLightAndData(200, 240, 0, 0);
        List<Quad> quads = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            float x = (i & 15);
            float y = ((i >> 4) & 15);
            float z = ((i >> 8) & 15);
            int[] uv = texturedQuadUv(i & 255, (i >> 2) & 255, (i & 255) + 16, ((i >> 2) & 255) + 16);
            quads.add(makeCardinalQuad(FACING_POS_Y, y, x, z, 1.0f, 1.0f, 0xFF000000 | i, uv, light));
        }

        int[] segs = pairedSegments(new int[][] {
                { count * 4, FACING_POS_Y }, { 0, 0 }, { 0, 2 }, { 0, 3 }, { 0, 4 }, { 0, 5 }, { 0, 6 }
        });

        try (Arena arena = Arena.ofConfined()) {
            MemorySegment buf = arena.allocate((long) count * QUAD_STRIDE);
            for (int i = 0; i < count; i++) writeQuad(buf, i, quads.get(i));

            float[] bounds = new float[6];
            int[] stats = new int[4];
            int flags = NeonQuadOptimizer.DEFAULT_NON_TRANSLUCENT_FLAGS | NeonQuadOptimizer.OPT_GREEDY_MERGE;
            assertEquals(0, NeonQuadOptimizer.nativeOptimizeMesh(
                    buf.address(), (int) buf.byteSize(), segs, flags, bounds, stats));

            assertEquals(count, stats[NeonQuadOptimizer.STAT_QUADS_BEFORE]);
            assertEquals(count, stats[NeonQuadOptimizer.STAT_QUADS_AFTER]);
            assertEquals(0, stats[NeonQuadOptimizer.STAT_QUADS_MERGED]);
            assertEquals(0, stats[NeonQuadOptimizer.STAT_QUADS_CULLED]);
            assertEquals(0.0f, bounds[0], 1e-4f);
            assertEquals(0.0f, bounds[1], 1e-4f);
            assertEquals(0.0f, bounds[2], 1e-4f);
            assertEquals(16.0f, bounds[3], 1e-4f);
            assertEquals(15.0f, bounds[4], 1e-4f);
            assertEquals(16.0f, bounds[5], 1e-4f);
        }
    }

    @Test
    void concurrentWorkerThreadsOptimizeDeterministically() throws Exception {
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Callable<Integer>> tasks = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                tasks.add(() -> {
                    int light = packLightAndData(240, 240, 1, 0);
                    int tex = packTex(50, 50);
                    List<Quad> grid = new ArrayList<>();
                    for (int u = 0; u < 4; u++) {
                        for (int v = 0; v < 4; v++) {
                            grid.add(makeCardinalQuad(FACING_POS_X, 5.0f, u, v, 1.0f, 1.0f, 0xFFAA5533, constantTex(tex), light));
                        }
                    }
                    // Duplicate first quad
                    grid.add(grid.get(0));

                    int[] segs = pairedSegments(new int[][] {
                            { grid.size() * 4, FACING_POS_X }, { 0, 1 }, { 0, 2 }, { 0, 3 }, { 0, 4 }, { 0, 5 }, { 0, 6 }
                    });
                    try (Arena arena = Arena.ofConfined()) {
                        MemorySegment buf = arena.allocate((long) grid.size() * QUAD_STRIDE);
                        for (int i = 0; i < grid.size(); i++) writeQuad(buf, i, grid.get(i));
                        float[] bounds = new float[6];
                        int[] stats = new int[4];
                        int flags = NeonQuadOptimizer.DEFAULT_NON_TRANSLUCENT_FLAGS | NeonQuadOptimizer.OPT_GREEDY_MERGE;
                        assertEquals(0, NeonQuadOptimizer.nativeOptimizeMesh(
                                buf.address(), (int) buf.byteSize(), segs, flags, bounds, stats));
                        assertEquals(1, stats[NeonQuadOptimizer.STAT_QUADS_AFTER]);
                        assertEquals(1, stats[NeonQuadOptimizer.STAT_QUADS_CULLED]);
                        assertEquals(15, stats[NeonQuadOptimizer.STAT_QUADS_MERGED]);
                        return stats[NeonQuadOptimizer.STAT_QUADS_AFTER];
                    }
                });
            }
            for (Future<Integer> f : pool.invokeAll(tasks)) {
                assertEquals(1, f.get());
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
