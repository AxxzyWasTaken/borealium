package org.aurora.borealium.cull;

import org.aurora.borealium.api.BorealiumNative;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.BitSet;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive verification suite for horizontal (XZ-only) circular render distance culling
 * across {@link CircularRenderDistance}, {@link SectionCullSorter} (Panama FFM), JNI, and
 * pure-Java fallback paths.
 */
class CircularRenderDistanceTest {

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

    @Test
    void lowRenderDistancesNeverCullAnyChunks() {
        for (int rd : new int[]{-1, 0, 1, 2, 3, 4}) {
            assertFalse(CircularRenderDistance.isActiveForRenderDistance(rd),
                    "Circular RD must be disabled for RD=" + rd);
            assertEquals(0.0f, CircularRenderDistance.computeCutoffBlocks(rd),
                    "Cutoff blocks must be 0.0f for RD=" + rd);
        }

        // Verify full (2*RD+1)^2 square grid has ZERO culling for RD=2 and RD=4 in SectionCullSorter
        for (int rd : new int[]{2, 4}) {
            int side = 2 * rd + 1;
            int n = side * side;
            SectionCullSorter sorter = new SectionCullSorter(n);
            int idx = 0;
            for (int cx = -rd; cx <= rd; cx++) {
                for (int cz = -rd; cz <= rd; cz++) {
                    float x0 = cx * 16.0f;
                    float z0 = cz * 16.0f;
                    sorter.setSectionBounds(idx++, x0, 0.0f, z0, x0 + 16.0f, 16.0f, z0 + 16.0f);
                }
            }
            float cutoff = CircularRenderDistance.computeCutoffBlocks(rd);
            int visible = sorter.cullAndSort(n, false, 8.0f, 64.0f, 8.0f, 0.0f, false, cutoff);
            assertEquals(n, visible, "Zero chunks may be culled at RD=" + rd);
            assertEquals(0, sorter.lastStats().fogCulled, "fogCulled must be 0 at RD=" + rd);
        }
    }

    @Test
    void circularCutoffMatrixAcrossRd8_12_16_32PreservesCardinalsCullsCornersAndCuts21Percent() {
        assertTrue(BorealiumNative.ensureLoaded(), "Native library must be loaded");

        int[] renderDistances = {8, 12, 16, 32};
        for (int rd : renderDistances) {
            assertTrue(CircularRenderDistance.isActiveForRenderDistance(rd));
            float cutoff = CircularRenderDistance.computeCutoffBlocks(rd);
            assertEquals(rd * 16.0f, cutoff, 1e-4f);

            int side = 2 * rd + 1;
            int n = side * side;
            SectionCullSorter sorter = new SectionCullSorter(n);
            int[] chunkDx = new int[n];
            int[] chunkDz = new int[n];

            int idx = 0;
            for (int cx = -rd; cx <= rd; cx++) {
                for (int cz = -rd; cz <= rd; cz++) {
                    chunkDx[idx] = cx;
                    chunkDz[idx] = cz;
                    float x0 = cx * 16.0f;
                    float z0 = cz * 16.0f;
                    sorter.setSectionBounds(idx, x0, 64.0f, z0, x0 + 16.0f, 80.0f, z0 + 16.0f);
                    idx++;
                }
            }

            // Camera at chunk (0,0) center (8.0, 72.0, 8.0)
            int visible = sorter.cullAndSort(n, false, 8.0f, 72.0f, 8.0f, 0.0f, false, cutoff);
            CullStats stats = sorter.lastStats();
            assertEquals(n, stats.submitted);
            assertEquals(0, stats.frustumCulled);
            assertEquals(0, stats.hizCulled);
            assertEquals(n - visible, stats.fogCulled);
            assertEquals(visible, stats.visible);

            BitSet kept = new BitSet(n);
            for (int k = 0; k < visible; k++) {
                kept.set(sorter.getSortedIndex(k));
            }

            for (int i = 0; i < n; i++) {
                int dx = chunkDx[i];
                int dz = chunkDz[i];
                boolean expected = CircularRenderDistance.isChunkWithinRadius(dx, dz, rd);
                assertEquals(expected, kept.get(i),
                        "Mismatch at RD=" + rd + " chunk (" + dx + "," + dz + ")");

                // All 4 cardinal extremes MUST be preserved
                if ((Math.abs(dx) == rd && dz == 0) || (dx == 0 && Math.abs(dz) == rd)) {
                    assertTrue(kept.get(i),
                            "Cardinal chunk (" + dx + "," + dz + ") must be preserved at RD=" + rd);
                }
                // All 4 far corners MUST be culled
                if (Math.abs(dx) == rd && Math.abs(dz) == rd) {
                    assertFalse(kept.get(i),
                            "Corner chunk (" + dx + "," + dz + ") must be culled at RD=" + rd);
                }
            }

            // Validates the raw circle-vs-square geometric reduction of the kernel itself
            // (in-game Sodium OcclusionCuller already cylinder-culls full-size sections).
            double culledPct = 100.0 * stats.fogCulled / n;
            double minPct = (rd >= 12) ? 19.0 : 15.0;
            assertTrue(culledPct >= minPct && culledPct <= 23.0,
                    "Expected ~20-21% section reduction at RD=" + rd + ", got " + culledPct + "%");
        }
    }

    @Test
    void subChunkCameraOffsetSweepNeverPopsAnySectionInsideNominalFogRadius() {
        assertTrue(BorealiumNative.ensureLoaded(), "Native library must be loaded");

        // Explicit regression check for RD=5, cam=(9.7, 9.7), chunk=(+4, +4):
        // nearest corner (64, 64) is 76.79 blocks from camera (< 80.0 = 16*5), MUST NOT be culled!
        float cutoff5 = CircularRenderDistance.computeCutoffBlocks(5);
        assertEquals(80.0f, cutoff5, 1e-4f);
        assertTrue(CircularRenderDistance.isSectionWithinRadius(
                64.0f, 64.0f, 80.0f, 80.0f, 9.7f, 9.7f, cutoff5),
                "Chunk (+4,+4) with nearest corner inside 16*RD=80 must NEVER be culled at cam=(9.7, 9.7)");

        float[] offsets = {0.01f, 4.0f, 8.0f, 9.7f, 12.0f, 15.99f};
        for (int rd : new int[]{5, 8, 12, 16}) {
            float cutoff = CircularRenderDistance.computeCutoffBlocks(rd);
            float nominalSq = (rd * 16.0f) * (rd * 16.0f);
            int side = 2 * rd + 1;
            int n = side * side;
            SectionCullSorter sorter = new SectionCullSorter(n);

            int idx = 0;
            int[] chunkDx = new int[n];
            int[] chunkDz = new int[n];
            for (int cx = -rd; cx <= rd; cx++) {
                for (int cz = -rd; cz <= rd; cz++) {
                    chunkDx[idx] = cx;
                    chunkDz[idx] = cz;
                    float x0 = cx * 16.0f;
                    float z0 = cz * 16.0f;
                    sorter.setSectionBounds(idx, x0, 64.0f, z0, x0 + 16.0f, 80.0f, z0 + 16.0f);
                    idx++;
                }
            }

            for (float camX : offsets) {
                for (float camZ : offsets) {
                    int visible = sorter.cullAndSort(n, false, camX, 72.0f, camZ, 0.0f, false, cutoff);
                    BitSet kept = new BitSet(n);
                    for (int k = 0; k < visible; k++) {
                        kept.set(sorter.getSortedIndex(k));
                    }
                    for (int i = 0; i < n; i++) {
                        int cx = chunkDx[i];
                        int cz = chunkDz[i];
                        float x0 = cx * 16.0f;
                        float z0 = cz * 16.0f;
                        float dx = Math.max(0.0f, Math.max(x0 - camX, camX - (x0 + 16.0f)));
                        float dz = Math.max(0.0f, Math.max(z0 - camZ, camZ - (z0 + 16.0f)));
                        boolean nearestInsideNominal = (dx * dx + dz * dz) <= nominalSq;

                        assertEquals(nearestInsideNominal, kept.get(i),
                                "Mismatch at RD=" + rd + " cam=(" + camX + "," + camZ
                                        + ") chunk=(" + cx + "," + cz + ")");
                        if ((Math.abs(cx) == rd && cz == 0) || (cx == 0 && Math.abs(cz) == rd)) {
                            assertTrue(kept.get(i),
                                    "Cardinal chunk (" + cx + "," + cz + ") popped at RD=" + rd
                                            + " cam=(" + camX + "," + camZ + ")");
                        }
                        if (Math.abs(cx) == rd && Math.abs(cz) == rd) {
                            assertFalse(kept.get(i),
                                    "Far corner (" + cx + "," + cz + ") should cull at RD=" + rd
                                            + " cam=(" + camX + "," + camZ + ")");
                        }
                    }
                }
            }
        }
    }

    @Test
    void verticalColumnIsNeverClippedAtExtremeAltitudesForNetherEndAndElytra() {
        int rd = 12;
        float cutoff = CircularRenderDistance.computeCutoffBlocks(rd);

        // 24 vertical sections spanning Y=-64..+320 directly at camera XZ=(8, 8),
        // with camera high above world at Y=300 (e.g. Elytra or Nether roof / End void)
        int sectionsY = 24;
        SectionCullSorter sorter = new SectionCullSorter(sectionsY);
        for (int sy = 0; sy < sectionsY; sy++) {
            float y0 = (sy - 4) * 16.0f; // -64 .. +304
            sorter.setSectionBounds(sy, 0.0f, y0, 0.0f, 16.0f, y0 + 16.0f, 16.0f);
        }

        int visible = sorter.cullAndSort(sectionsY, false, 8.0f, 300.0f, 8.0f, 0.0f, false, cutoff);
        assertEquals(sectionsY, visible,
                "Circular RD cutoff MUST be purely horizontal XZ and NEVER clip vertical columns");
        assertEquals(0, sorter.lastStats().fogCulled);
    }

    @Test
    void spectatorAndTeleportCameraJumpImmediatelyReCentersCircularRadius() {
        int rd = 12;
        float cutoff = CircularRenderDistance.computeCutoffBlocks(rd);

        // Two isolated clusters 2000 blocks apart (simulating /tp or spectator jump)
        SectionCullSorter sorter = new SectionCullSorter(2);
        sorter.setSectionBounds(0, 0.0f, 64.0f, 0.0f, 16.0f, 80.0f, 16.0f);         // origin cluster
        sorter.setSectionBounds(1, 2000.0f, 64.0f, 2000.0f, 2016.0f, 80.0f, 2016.0f); // teleport target

        // Before teleport: camera at origin -> section 0 visible, section 1 culled
        int visBefore = sorter.cullAndSort(2, false, 8.0f, 70.0f, 8.0f, 0.0f, false, cutoff);
        assertEquals(1, visBefore);
        assertEquals(0, sorter.getSortedIndex(0));

        // After teleport: camera at (2008, 70, 2008) -> section 1 visible, section 0 culled
        int visAfter = sorter.cullAndSort(2, false, 2008.0f, 70.0f, 2008.0f, 0.0f, false, cutoff);
        assertEquals(1, visAfter);
        assertEquals(1, sorter.getSortedIndex(0));
    }

    @Test
    void ffmJniAndPureJavaFallbackAreBitExactWithCombinedFrustumFogCircularRdAndHiZ() {
        assertTrue(BorealiumNative.ensureLoaded());

        Matrix4f vp = new Matrix4f()
                .perspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 0.05f, 512.0f)
                .lookAt(5.25f, 72.5f, -3.75f, 80.0f, 68.0f, 95.0f, 0.0f, 1.0f, 0.0f);
        float[] planes = extractPlanes(vp);

        int n = 4099; // Deliberately non-multiple of 4 and 64
        SectionCullSorter ffmSorter = new SectionCullSorter(n);
        SectionCullSorter jniSorter = new SectionCullSorter(n);
        SectionCullSorter javaSorter = new SectionCullSorter(n);
        ffmSorter.setFrustumPlanes(planes);
        jniSorter.setFrustumPlanes(planes);
        javaSorter.setFrustumPlanes(planes);

        Random rng = new Random(0xC12C1A2L);
        for (int i = 0; i < n; i++) {
            float x0 = (rng.nextInt(33) - 16) * 16.0f;
            float y0 = (rng.nextInt(16) - 4) * 16.0f;
            float z0 = (rng.nextInt(33) - 16) * 16.0f;
            float dx = 4.0f + rng.nextFloat() * 12.0f;
            float dy = 4.0f + rng.nextFloat() * 12.0f;
            float dz = 4.0f + rng.nextFloat() * 12.0f;
            ffmSorter.setSectionBounds(i, x0, y0, z0, x0 + dx, y0 + dy, z0 + dz);
            jniSorter.setSectionBounds(i, x0, y0, z0, x0 + dx, y0 + dy, z0 + dz);
            javaSorter.setSectionBounds(i, x0, y0, z0, x0 + dx, y0 + dy, z0 + dz);
        }

        // Populate identical Hi-Z visibility bitsets (~75% visible)
        int words = (n + 63) >>> 6;
        ByteBuffer h1 = ffmSorter.hizBitsetBuffer();
        ByteBuffer h2 = jniSorter.hizBitsetBuffer();
        ByteBuffer h3 = javaSorter.hizBitsetBuffer();
        for (int w = 0; w < words; w++) {
            long bits = rng.nextLong() | rng.nextLong();
            h1.putLong(w << 3, bits);
            h2.putLong(w << 3, bits);
            h3.putLong(w << 3, bits);
        }

        float circularCutoff = CircularRenderDistance.computeCutoffBlocks(12); // 192.0f
        float fogCutoff = 224.0f;

        int ffmVis = ffmSorter.cullAndSort(n, true, 5.25f, 72.5f, -3.75f, fogCutoff, true, circularCutoff);
        int jniVis = jniSorter.cullAndSortViaJni(n, true, 5.25f, 72.5f, -3.75f, fogCutoff, true, circularCutoff);
        int javaVis = javaSorter.cullAndSortViaJavaFallback(n, true, 5.25f, 72.5f, -3.75f, fogCutoff, true, circularCutoff);

        assertEquals(ffmVis, jniVis, "FFM vs JNI visible count mismatch");
        assertEquals(ffmVis, javaVis, "FFM vs pure-Java fallback visible count mismatch");

        assertEquals(ffmSorter.lastStats().frustumCulled, jniSorter.lastStats().frustumCulled);
        assertEquals(ffmSorter.lastStats().fogCulled, jniSorter.lastStats().fogCulled);
        assertEquals(ffmSorter.lastStats().hizCulled, jniSorter.lastStats().hizCulled);

        assertEquals(ffmSorter.lastStats().frustumCulled, javaSorter.lastStats().frustumCulled);
        assertEquals(ffmSorter.lastStats().fogCulled, javaSorter.lastStats().fogCulled);
        assertEquals(ffmSorter.lastStats().hizCulled, javaSorter.lastStats().hizCulled);

        for (int k = 0; k < ffmVis; k++) {
            assertEquals(ffmSorter.getSortedIndex(k), jniSorter.getSortedIndex(k),
                    "FFM vs JNI order diverged at k=" + k);
            assertEquals(ffmSorter.getSortedIndex(k), javaSorter.getSortedIndex(k),
                    "FFM vs Java order diverged at k=" + k);
        }

        // Non-positive and non-finite circularRdCutoff disables circular culling cleanly
        int noCirc = ffmSorter.cullAndSort(n, false, 5.25f, 72.5f, -3.75f, 0.0f, false, 0.0f);
        assertEquals(n, noCirc);
        assertEquals(n, ffmSorter.cullAndSort(n, false, 5.25f, 72.5f, -3.75f, 0.0f, false, -16.0f));
        assertEquals(n, ffmSorter.cullAndSort(n, false, 5.25f, 72.5f, -3.75f, 0.0f, false, Float.NaN));
        assertEquals(n, ffmSorter.cullAndSort(n, false, 5.25f, 72.5f, -3.75f, 0.0f, false, Float.POSITIVE_INFINITY));
    }
}
