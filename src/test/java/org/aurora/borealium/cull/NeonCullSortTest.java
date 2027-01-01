package org.aurora.borealium.cull;

import net.caffeinemc.mods.sodium.client.util.iterator.ReversibleByteArrayIterator;
import net.caffeinemc.mods.sodium.client.util.iterator.ReversibleObjectArrayIterator;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.api.BorealiumNative;
import org.joml.FrustumIntersection;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.BitSet;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive verification suite for Track 5 (ARM64 NEON / C11 scalar tight-AABB
 * frustum + cylindrical fog + Hi-Z culler and 2-pass 8-bit O(N) front-to-back radix sorter)
 * running against the real compiled {@code libborealium_native.so}.
 */
class NeonCullSortTest {

    private static float[] extractPlanes(Matrix4f viewProj) {
        float[] planes = new float[24];
        Vector4f v = new Vector4f();
        for (int p = 0; p < 6; p++) {
            viewProj.frustumPlane(p, v);
            planes[p * 4] = v.x;
            planes[p * 4 + 1] = v.y;
            planes[p * 4 + 2] = v.z;
            planes[p * 4 + 3] = v.w;
        }
        return planes;
    }

    private static float centerDistSq(
            float x0, float y0, float z0,
            float x1, float y1, float z1,
            float camX, float camY, float camZ
    ) {
        float cx = (x0 + x1) * 0.5f - camX;
        float cy = (y0 + y1) * 0.5f - camY;
        float cz = (z0 + z1) * 0.5f - camZ;
        return (cx * cx + cy * cy) + cz * cz;
    }

    @Test
    void nativeLibraryLoadsSuccessfully() {
        assertTrue(BorealiumNative.ensureLoaded(), "libborealium_native.so must load in tests");
        assertTrue(NativeCuller.isNativeAvailable(), "NativeCuller JNI bindings must be active");
        assertEquals(1, BorealiumNative.nativeAbiVersion());
    }

    @Test
    void frustumCullingMatchesJomlExactnessOver12000Sections() {
        assertTrue(NativeCuller.isNativeAvailable());

        Matrix4f vp = new Matrix4f()
                .perspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 0.05f, 512.0f)
                .lookAt(12.5f, 70.25f, -34.75f, 60.0f, 62.0f, 45.0f, 0.0f, 1.0f, 0.0f);
        FrustumIntersection jomlFrustum = new FrustumIntersection(vp);
        float[] planes = extractPlanes(vp);

        // 25 x 12 x 41 = 12,300 sections + 3 edge cases (flat quad, point, empty sentinel)
        int gridX = 25, gridY = 12, gridZ = 41;
        int n = gridX * gridY * gridZ + 3;
        SectionCullSorter sorter = new SectionCullSorter(n);
        sorter.setFrustumPlanes(planes);

        float[] minX = new float[n];
        float[] minY = new float[n];
        float[] minZ = new float[n];
        float[] maxX = new float[n];
        float[] maxY = new float[n];
        float[] maxZ = new float[n];
        BitSet expectedVisible = new BitSet(n);

        Random rng = new Random(0xB0EA1100L);
        int idx = 0;
        for (int sx = -12; sx <= 12; sx++) {
            for (int sy = -2; sy < 10; sy++) {
                for (int sz = -20; sz <= 20; sz++) {
                    float bx = sx * 16.0f;
                    float by = sy * 16.0f;
                    float bz = sz * 16.0f;
                    float x0 = bx + rng.nextFloat() * 4.0f;
                    float y0 = by + rng.nextFloat() * 4.0f;
                    float z0 = bz + rng.nextFloat() * 4.0f;
                    float x1 = bx + 8.0f + rng.nextFloat() * 8.0f;
                    float y1 = by + 8.0f + rng.nextFloat() * 8.0f;
                    float z1 = bz + 8.0f + rng.nextFloat() * 8.0f;

                    minX[idx] = x0;
                    minY[idx] = y0;
                    minZ[idx] = z0;
                    maxX[idx] = x1;
                    maxY[idx] = y1;
                    maxZ[idx] = z1;
                    sorter.setSectionBounds(idx, x0, y0, z0, x1, y1, z1);
                    if (jomlFrustum.testAab(x0, y0, z0, x1, y1, z1)) {
                        expectedVisible.set(idx);
                    }
                    idx++;
                }
            }
        }

        // Degenerate flat plane inside frustum (minY == maxY must still pass!)
        minX[idx] = 20.0f; minY[idx] = 66.0f; minZ[idx] = -10.0f;
        maxX[idx] = 36.0f; maxY[idx] = 66.0f; maxZ[idx] = 6.0f;
        sorter.setSectionBounds(idx, minX[idx], minY[idx], minZ[idx], maxX[idx], maxY[idx], maxZ[idx]);
        assertTrue(jomlFrustum.testAab(minX[idx], minY[idx], minZ[idx], maxX[idx], maxY[idx], maxZ[idx]));
        expectedVisible.set(idx);
        idx++;

        // Degenerate single point inside frustum
        minX[idx] = 24.0f; minY[idx] = 68.0f; minZ[idx] = -12.0f;
        maxX[idx] = 24.0f; maxY[idx] = 68.0f; maxZ[idx] = -12.0f;
        sorter.setSectionBounds(idx, minX[idx], minY[idx], minZ[idx], maxX[idx], maxY[idx], maxZ[idx]);
        assertTrue(jomlFrustum.testAab(minX[idx], minY[idx], minZ[idx], maxX[idx], maxY[idx], maxZ[idx]));
        expectedVisible.set(idx);
        idx++;

        // Empty sentinel (minX > maxX) inside frustum must be culled
        minX[idx] = 30.0f; minY[idx] = 68.0f; minZ[idx] = -12.0f;
        maxX[idx] = 20.0f; maxY[idx] = 70.0f; maxZ[idx] = -8.0f;
        sorter.setSectionBounds(idx, minX[idx], minY[idx], minZ[idx], maxX[idx], maxY[idx], maxZ[idx]);
        // expectedVisible leaves this unset!

        int visCount = sorter.cullAndSort(n, true, 12.5f, 70.25f, -34.75f, 0.0f, false);
        CullStats stats = sorter.lastStats();
        assertEquals(n, stats.submitted);
        assertEquals(0, stats.fogCulled);
        assertEquals(0, stats.hizCulled);
        assertEquals(visCount, stats.visible);
        assertEquals(n, stats.frustumCulled + stats.fogCulled + stats.hizCulled + stats.visible);

        BitSet actualVisible = new BitSet(n);
        int prevKey = -1;
        for (int k = 0; k < visCount; k++) {
            int s = sorter.getSortedIndex(k);
            assertTrue(s >= 0 && s < n, "index out of range: " + s);
            assertFalse(actualVisible.get(s), "duplicate index emitted: " + s);
            actualVisible.set(s);

            float d2 = centerDistSq(minX[s], minY[s], minZ[s], maxX[s], maxY[s], maxZ[s], 12.5f, 70.25f, -34.75f);
            int key = NativeCuller.quantizeDistSq(d2);
            assertTrue(key >= prevKey, "front-to-back order violated at k=" + k + ": " + key + " < " + prevKey);
            prevKey = key;
        }

        assertEquals(expectedVisible, actualVisible, "Native frustum culling must match JOML testAab exactly");
        assertTrue(visCount > 1000 && stats.frustumCulled > 5000,
                "Expected realistic mix of visible (" + visCount + ") and culled (" + stats.frustumCulled + ")");
    }

    @Test
    void tightAabbCullsSignificantlyMoreSurfaceSectionsThanFullCube() {
        assertTrue(NativeCuller.isNativeAvailable());

        // Camera pitched upward at ~32 deg over flat surface terrain (sections only occupy Y=[0..2] of [0..16])
        // so the bottom frustum plane passes through the empty upper air [2..16] of surface chunks
        Matrix4f vp = new Matrix4f()
                .perspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 0.05f, 512.0f)
                .lookAt(0.0f, 18.0f, 0.0f, 0.0f, 56.0f, -60.0f, 0.0f, 1.0f, 0.0f);
        float[] planes = extractPlanes(vp);

        int n = 10_000; // 100 x 100 surface terrain grid
        SectionCullSorter fullSorter = new SectionCullSorter(n);
        SectionCullSorter tightSorter = new SectionCullSorter(n);
        fullSorter.setFrustumPlanes(planes);
        tightSorter.setFrustumPlanes(planes);

        int idx = 0;
        for (int sx = -50; sx < 50; sx++) {
            for (int sz = -90; sz < 10; sz++) {
                float x0 = sx * 16.0f;
                float z0 = sz * 16.0f;
                // Full 16x16x16 section cube at Y=[0..16]
                fullSorter.setSectionBounds(idx, x0, 0.0f, z0, x0 + 16.0f, 16.0f, z0 + 16.0f);
                // Tight occupied surface terrain AABB: only 2 blocks tall Y=[0..2]
                tightSorter.setSectionBounds(idx, x0, 0.0f, z0, x0 + 16.0f, 2.0f, z0 + 16.0f);
                idx++;
            }
        }

        int fullVis = fullSorter.cullAndSort(n, true, 0.0f, 18.0f, 0.0f, 0.0f, false);
        int tightVis = tightSorter.cullAndSort(n, true, 0.0f, 18.0f, 0.0f, 0.0f, false);

        BitSet fullSet = new BitSet(n);
        for (int k = 0; k < fullVis; k++) fullSet.set(fullSorter.getSortedIndex(k));
        for (int k = 0; k < tightVis; k++) {
            int s = tightSorter.getSortedIndex(k);
            assertTrue(fullSet.get(s), "Tight AABB visible section must always be subset of full cube");
        }

        assertTrue(fullVis > 500, "Full cube should have many visible sections, got " + fullVis);
        assertTrue(tightVis < fullVis, "Tight AABB must cull strictly more sections than full 16^3 cube");
        double reductionPct = 100.0 * (fullVis - tightVis) / fullVis;
        assertTrue(reductionPct >= 10.0,
                "Expected >= 10% extra culling from tight surface AABBs, got " + reductionPct + "%");
    }

    @Test
    void cylindricalFogCutoffTestsNearestPointHorizontallyAndVertically() {
        assertTrue(NativeCuller.isNativeAvailable());

        float camX = 100.0f, camY = 64.0f, camZ = -50.0f;
        float fogCutoff = 128.0f;
        SectionCullSorter sorter = new SectionCullSorter(8);

        // 0: Inside cylinder right at camera
        sorter.setSectionBounds(0, 96, 60, -54, 112, 76, -38);
        // 1: Center is 134 blocks away in X, but near edge is 126 blocks away (<= 128) -> VISIBLE!
        sorter.setSectionBounds(1, 226, 60, -54, 242, 76, -38);
        // 2: Near edge is 129 blocks away in X (> 128) -> FOG CULLED!
        sorter.setSectionBounds(2, 229, 60, -54, 245, 76, -38);
        // 3: Diagonal XZ near corner at (dx=90, dz=90) -> hypot = 127.28 <= 128 -> VISIBLE!
        sorter.setSectionBounds(3, 190, 60, 40, 206, 76, 56);
        // 4: Diagonal XZ near corner at (dx=92, dz=92) -> hypot = 130.11 > 128 -> FOG CULLED!
        sorter.setSectionBounds(4, 192, 60, 42, 208, 76, 58);
        // 5: Horizontally at camera, vertically dy = 120 <= 128 -> VISIBLE!
        sorter.setSectionBounds(5, 96, 184, -54, 112, 200, -38);
        // 6: Horizontally at camera, vertically dy = 130 > 128 -> FOG CULLED!
        sorter.setSectionBounds(6, 96, 194, -54, 112, 210, -38);
        // 7: Below camera, vertically dy = 129 > 128 -> FOG CULLED!
        sorter.setSectionBounds(7, 96, -81, -54, 112, -65, -38);

        int vis = sorter.cullAndSort(8, false, camX, camY, camZ, fogCutoff, false);
        assertEquals(4, vis);
        assertEquals(0, sorter.lastStats().frustumCulled);
        assertEquals(4, sorter.lastStats().fogCulled);
        assertEquals(4, sorter.lastStats().visible);

        BitSet got = new BitSet(8);
        for (int k = 0; k < vis; k++) got.set(sorter.getSortedIndex(k));
        assertTrue(got.get(0));
        assertTrue(got.get(1));
        assertTrue(got.get(3));
        assertTrue(got.get(5));

        // Non-positive or non-finite fogCutoff disables fog culling
        assertEquals(8, sorter.cullAndSort(8, false, camX, camY, camZ, 0.0f, false));
        assertEquals(8, sorter.cullAndSort(8, false, camX, camY, camZ, -Float.MAX_VALUE, false));
        assertEquals(8, sorter.cullAndSort(8, false, camX, camY, camZ, Float.POSITIVE_INFINITY, false));
        assertEquals(8, sorter.cullAndSort(8, false, camX, camY, camZ, Float.NaN, false));
    }

    @Test
    void externalHiZVisibilityOracleBitsetIntegration() {
        assertTrue(NativeCuller.isNativeAvailable());

        int n = 10_005; // Deliberately non-multiple of 4 and 64
        SectionCullSorter sorter = new SectionCullSorter(n);
        int[] sx = new int[n];
        int[] sy = new int[n];
        int[] sz = new int[n];

        for (int i = 0; i < n; i++) {
            sx[i] = i % 100;
            sy[i] = (i / 100) % 10;
            sz[i] = i / 1000;
            float x0 = sx[i] * 16.0f;
            float y0 = sy[i] * 16.0f;
            float z0 = sz[i] * 16.0f;
            sorter.setSectionBounds(i, x0, y0, z0, x0 + 16.0f, y0 + 16.0f, z0 + 16.0f);
        }

        // ALWAYS_VISIBLE fast path skips bitset fill
        assertFalse(SectionVisibilityOracle.ALWAYS_VISIBLE.fillVisibilityBitset(
                n, sx, sy, sz, sorter.hizBitsetBuffer()));

        // Custom lock-free oracle: occlude sections where ((x + y + z) % 3 == 0)
        SectionVisibilityOracle oracle = (x, y, z) -> ((x + y + z) % 3) != 0;
        ByteBuffer hizBuf = sorter.hizBitsetBuffer();
        assertTrue(oracle.fillVisibilityBitset(n, sx, sy, sz, hizBuf));

        int expectedVis = 0;
        for (int i = 0; i < n; i++) {
            if (oracle.isSectionVisible(sx[i], sy[i], sz[i])) expectedVis++;
        }

        int vis = sorter.cullAndSort(n, false, 0.0f, 0.0f, 0.0f, 0.0f, true);
        assertEquals(expectedVis, vis);
        assertEquals(n - expectedVis, sorter.lastStats().hizCulled);
        assertEquals(0, sorter.lastStats().frustumCulled);
        assertEquals(0, sorter.lastStats().fogCulled);

        int prevKey = -1;
        for (int k = 0; k < vis; k++) {
            int s = sorter.getSortedIndex(k);
            assertTrue(oracle.isSectionVisible(sx[s], sy[s], sz[s]),
                    "Hi-Z occluded section leaked into output at index " + s);
            float d2 = centerDistSq(
                    sx[s] * 16.0f, sy[s] * 16.0f, sz[s] * 16.0f,
                    sx[s] * 16.0f + 16.0f, sy[s] * 16.0f + 16.0f, sz[s] * 16.0f + 16.0f,
                    0.0f, 0.0f, 0.0f
            );
            int key = NativeCuller.quantizeDistSq(d2);
            assertTrue(key >= prevKey);
            prevKey = key;
        }
    }

    @Test
    void strictMonotonicFrontToBackSortingAndContrastingEdgeCases() {
        assertTrue(NativeCuller.isNativeAvailable());

        // 1. 20,000 random distances spanning 0 to 10^7
        int n = 20_000;
        float[] dists = new float[n];
        Random rng = new Random(0x5EED1234L);
        for (int i = 0; i < n; i++) {
            float r = rng.nextFloat();
            dists[i] = (i == 1337) ? 0.0f : (r * r * 4_000_000.0f);
        }

        SectionCullSorter sorter = new SectionCullSorter(n);
        int outCount = sorter.radixSortFrontToBack(dists, n);
        assertEquals(n, outCount);

        BitSet seen = new BitSet(n);
        int prevKey = -1;
        for (int k = 0; k < n; k++) {
            int idx = sorter.getSortedIndex(k);
            assertFalse(seen.get(idx), "Duplicate index in radix sort output");
            seen.set(idx);
            int key = NativeCuller.quantizeDistSq(dists[idx]);
            assertTrue(key >= prevKey, "Non-monotonic radix sort at k=" + k);
            prevKey = key;
        }
        assertEquals(1337, sorter.getSortedIndex(0), "Zero-distance section must sort strictly first");

        // 2. Adversarial contrasting workloads:
        //    (a) All-identical distances (single bucket collision -> skipLo && skipHi path)
        float[] allSame = new float[2049];
        java.util.Arrays.fill(allSame, 4096.0f);
        assertEquals(2049, sorter.radixSortFrontToBack(allSame, 2049));
        for (int i = 0; i < 2049; i++) {
            assertEquals(i, sorter.getSortedIndex(i), "Stable order preserved for identical keys");
        }

        //    (b) Single high byte with varying low bytes (skipHi fast path)
        float[] narrowBand = new float[1025];
        for (int i = 0; i < 1025; i++) {
            narrowBand[i] = 256.0f + (1024 - i) * 0.25f; // all in [256..512), same exponent
        }
        assertEquals(1025, sorter.radixSortFrontToBack(narrowBand, 1025));
        int prevNarrow = -1;
        for (int k = 0; k < 1025; k++) {
            int key = NativeCuller.quantizeDistSq(narrowBand[sorter.getSortedIndex(k)]);
            assertTrue(key >= prevNarrow);
            prevNarrow = key;
        }

        //    (c) Odd non-multiple-of-4 sizes and empty/single cases
        int[] oddSizes = {0, 1, 2, 3, 5, 7, 63, 64, 65, 255, 257};
        for (int sz : oddSizes) {
            float[] arr = new float[sz];
            for (int i = 0; i < sz; i++) arr[i] = (sz - i) * 17.5f;
            assertEquals(sz, sorter.radixSortFrontToBack(arr, sz));
            int pk = -1;
            for (int k = 0; k < sz; k++) {
                int key = NativeCuller.quantizeDistSq(arr[sorter.getSortedIndex(k)]);
                assertTrue(key >= pk);
                pk = key;
            }
        }
    }

    @Test
    void sodiumReversibleIteratorsPreserveOpaqueFrontToBackAndTranslucentBackToFront() {
        // Verify Sodium's reversible iterators used by DefaultChunkRenderer:
        // - iterator(false) for SOLID/CUTOUT -> front-to-back (0 .. N-1)
        // - iterator(true) for TRANSLUCENT -> back-to-front (N-1 .. 0)
        ObjectArrayList<Integer> frontToBackRegions = new ObjectArrayList<>();
        byte[] frontToBackSections = new byte[16];
        for (int i = 0; i < 16; i++) {
            frontToBackRegions.add(i); // distance rank 0 (nearest) .. 15 (farthest)
            frontToBackSections[i] = (byte) i;
        }

        ReversibleObjectArrayIterator<Integer> opaqueRegions =
                new ReversibleObjectArrayIterator<>(frontToBackRegions, false);
        ReversibleObjectArrayIterator<Integer> translucentRegions =
                new ReversibleObjectArrayIterator<>(frontToBackRegions, true);

        for (int expected = 0; expected < 16; expected++) {
            assertTrue(opaqueRegions.hasNext());
            assertEquals(expected, opaqueRegions.next(), "Opaque pass must iterate front-to-back");
        }
        for (int expected = 15; expected >= 0; expected--) {
            assertTrue(translucentRegions.hasNext());
            assertEquals(expected, translucentRegions.next(), "Translucent pass must iterate back-to-front");
        }

        ReversibleByteArrayIterator opaqueSections =
                new ReversibleByteArrayIterator(frontToBackSections, 16, false);
        ReversibleByteArrayIterator translucentSections =
                new ReversibleByteArrayIterator(frontToBackSections, 16, true);
        for (int expected = 0; expected < 16; expected++) {
            assertEquals(expected, opaqueSections.nextByteAsInt());
        }
        for (int expected = 15; expected >= 0; expected--) {
            assertEquals(expected, translucentSections.nextByteAsInt());
        }
    }

    @Test
    void postCullPrevStateSyncPreventsBatchInvalidationThrash() {
        byte[] dstSections = new byte[256];
        long[] dstMap = new long[4];
        long[] prevMap = new long[4];
        int[] prevCount = new int[]{0};
        long[] lastSig = new long[]{Long.MIN_VALUE};

        // 12 surviving sections out of 14 pre-cull sections
        byte[] src12 = new byte[256];
        for (int i = 0; i < 12; i++) {
            src12[i] = (byte) (i * 5 + 1);
        }
        // Simulate Sodium's add() having populated 14 bits in dstMap
        for (int i = 0; i < 14; i++) {
            int idx = i * 5 + 1;
            dstMap[idx >>> 6] |= (1L << (idx & 63));
        }

        // Frame 1: initial population (prevCount=0 -> newCount=12) MUST invalidate once and sync prevCount/prevMap
        assertTrue(BorealiumCullHooks.shouldInvalidateAndSyncPrevState(
                src12, 0, 14, 12, prevCount, dstSections, dstMap, prevMap, lastSig, false));
        assertEquals(12, prevCount[0]);
        assertArrayEquals(dstMap, prevMap);
        int bitCount = 0;
        for (long w : prevMap) bitCount += Long.bitCount(w);
        assertEquals(12, bitCount, "prevSectionsWithGeometryMap must match post-cull 12 sections");

        // Frames 2..20: Sodium repopulates 14 pre-cull sections every frame, Track 5 culls to same 12 in same order
        // -> MUST return false (ZERO clearAllCachedBatches() thrash!)
        for (int frame = 2; frame <= 20; frame++) {
            java.util.Arrays.fill(dstMap, 0L);
            for (int i = 0; i < 14; i++) {
                int idx = i * 5 + 1;
                dstMap[idx >>> 6] |= (1L << (idx & 63));
            }
            assertFalse(
                    BorealiumCullHooks.shouldInvalidateAndSyncPrevState(
                            src12, 0, 14, 12, prevCount, dstSections, dstMap, prevMap, lastSig, false),
                    "Steady culled frame " + frame + " must NOT invalidate cached batches"
            );
            assertEquals(12, prevCount[0]);
            assertArrayEquals(dstMap, prevMap);
        }

        // Same 12-section set, swapped front-to-back order -> MUST invalidate once, then stabilize
        byte[] reordered12 = src12.clone();
        byte tmp = reordered12[0];
        reordered12[0] = reordered12[1];
        reordered12[1] = tmp;
        assertTrue(BorealiumCullHooks.shouldInvalidateAndSyncPrevState(
                reordered12, 0, 14, 12, prevCount, dstSections, dstMap, prevMap, lastSig, false));
        assertFalse(BorealiumCullHooks.shouldInvalidateAndSyncPrevState(
                reordered12, 0, 14, 12, prevCount, dstSections, dstMap, prevMap, lastSig, false));

        // Set change with same count (12 -> 12 different section) while clearedInPrepare=true:
        // must suppress duplicate clear while still syncing prevMap & lastSig!
        byte[] replaced12 = reordered12.clone();
        replaced12[11] = (byte) 200;
        assertFalse(BorealiumCullHooks.shouldInvalidateAndSyncPrevState(
                replaced12, 0, 14, 12, prevCount, dstSections, dstMap, prevMap, lastSig, true));
        assertEquals(12, prevCount[0]);
        assertTrue((prevMap[200 >>> 6] & (1L << (200 & 63))) != 0L);
        assertFalse(BorealiumCullHooks.shouldInvalidateAndSyncPrevState(
                replaced12, 0, 14, 12, prevCount, dstSections, dstMap, prevMap, lastSig, false));

        // Drop from 12 -> 0 sections: invalidates once, clears prevCount & prevMap, then stays clean
        java.util.Arrays.fill(dstMap, 0L);
        assertTrue(BorealiumCullHooks.shouldInvalidateAndSyncPrevState(
                replaced12, 0, 0, 0, prevCount, dstSections, dstMap, prevMap, lastSig, false));
        assertEquals(0, prevCount[0]);
        assertArrayEquals(new long[4], prevMap);
        assertFalse(BorealiumCullHooks.shouldInvalidateAndSyncPrevState(
                replaced12, 0, 0, 0, prevCount, dstSections, dstMap, prevMap, lastSig, false));
    }

    @Test
    void providerRegistrationAndNullFallbackSafety() {
        try {
            assertSame(TightBoundsProvider.FULL_SECTION, BorealiumCullHooks.getTightBoundsProvider());
            assertSame(SectionVisibilityOracle.ALWAYS_VISIBLE, BorealiumCullHooks.getVisibilityOracle());

            TightBoundsProvider customBounds = (sx, sy, sz, out) -> {
                out[0] = 1; out[1] = 2; out[2] = 3;
                out[3] = 14; out[4] = 15; out[5] = 16;
                return true;
            };
            SectionVisibilityOracle customOracle = (sx, sy, sz) -> (sx & 1) == 0;

            BorealiumCullHooks.setTightBoundsProvider(customBounds);
            BorealiumCullHooks.setVisibilityOracle(customOracle);
            assertSame(customBounds, BorealiumCullHooks.getTightBoundsProvider());
            assertSame(customOracle, BorealiumCullHooks.getVisibilityOracle());

            BorealiumCullHooks.setTightBoundsProvider(null);
            BorealiumCullHooks.setVisibilityOracle(null);
            assertSame(TightBoundsProvider.FULL_SECTION, BorealiumCullHooks.getTightBoundsProvider());
            assertSame(SectionVisibilityOracle.ALWAYS_VISIBLE, BorealiumCullHooks.getVisibilityOracle());
        } finally {
            BorealiumCullHooks.setTightBoundsProvider(null);
            BorealiumCullHooks.setVisibilityOracle(null);
        }
    }

    @Test
    void benchmark20000SectionsThroughputAndMetrics() {
        assertTrue(NativeCuller.isNativeAvailable());

        int n = 20_000;
        Matrix4f vp = new Matrix4f()
                .perspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 0.05f, 512.0f)
                .lookAt(0.0f, 64.0f, 0.0f, 100.0f, 58.0f, 100.0f, 0.0f, 1.0f, 0.0f);
        float[] planes = extractPlanes(vp);

        SectionCullSorter sorter = new SectionCullSorter(n);
        sorter.setFrustumPlanes(planes);

        Random rng = new Random(0xC0FFEE42L);
        for (int i = 0; i < n; i++) {
            float x = (rng.nextInt(64) - 32) * 16.0f;
            float y = (rng.nextInt(16) - 4) * 16.0f;
            float z = (rng.nextInt(64) - 32) * 16.0f;
            float h = 2.0f + rng.nextFloat() * 14.0f;
            sorter.setSectionBounds(i, x, y, z, x + 16.0f, y + h, z + 16.0f);
        }

        // Populate Hi-Z bitset (keep ~85% visible)
        ByteBuffer hizBuf = sorter.hizBitsetBuffer();
        int words = (n + 63) >>> 6;
        for (int w = 0; w < words; w++) {
            hizBuf.putLong(w << 3, 0xEEEEEEEEEEEEEEEEL);
        }

        // Warmup
        int vis = 0;
        for (int iter = 0; iter < 20; iter++) {
            vis = sorter.cullAndSort(n, true, 0.0f, 64.0f, 0.0f, 384.0f, true);
        }

        int runs = 50;
        long t0 = System.nanoTime();
        for (int iter = 0; iter < runs; iter++) {
            vis = sorter.cullAndSort(n, true, 0.0f, 64.0f, 0.0f, 384.0f, true);
        }
        long elapsedNs = System.nanoTime() - t0;
        double avgMs = (elapsedNs / (double) runs) / 1_000_000.0;

        CullStats st = sorter.lastStats();
        BorealiumMetrics.INSTANCE.sectionsSubmitted.set(st.submitted);
        BorealiumMetrics.INSTANCE.sectionsFrustumCulled.set(st.totalGeometricCulled());
        BorealiumMetrics.INSTANCE.sectionsHiZCulled.set(st.hizCulled);
        BorealiumMetrics.INSTANCE.sectionsDrawn.set(st.visible);
        BorealiumMetrics.INSTANCE.lastCullTimeNs.set(elapsedNs / runs);

        System.out.printf(
                "[Track 5 Bench] 20,000 sections (neon=%b): avg=%.4f ms/pass | submitted=%d frustum=%d fog=%d hiz=%d visible=%d%n",
                NativeCuller.isNeonEnabled(), avgMs, st.submitted, st.frustumCulled, st.fogCulled, st.hizCulled, st.visible
        );

        assertEquals(n, st.submitted);
        assertEquals(vis, st.visible);
        assertEquals(n, st.frustumCulled + st.fogCulled + st.hizCulled + st.visible);
        assertTrue(avgMs < 5.0, "20,000 section cull+sort should complete well under 5 ms (got " + avgMs + " ms)");
    }
}
