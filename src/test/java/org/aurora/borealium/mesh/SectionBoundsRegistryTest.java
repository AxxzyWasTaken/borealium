package org.aurora.borealium.mesh;

import net.minecraft.core.SectionPos;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.cull.SectionCullSorter;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

final class SectionBoundsRegistryTest {

    @Test
    void packSectionPosMatchesMinecraftSectionPosAsLong() {
        int[] coords = { 0, 1, -1, 15, -16, 12345, -12345, 2000000, -2000000 };
        int[] ys = { -2048, -4, 0, 1, 20, 2047 };
        for (int x : coords) {
            for (int y : ys) {
                for (int z : coords) {
                    assertEquals(SectionPos.asLong(x, y, z),
                            SectionBoundsRegistry.packSectionPos(x, y, z),
                            "Mismatch for (" + x + "," + y + "," + z + ")");
                }
            }
        }
    }

    @Test
    void sectionBoundsMathAndUnion() {
        SectionBounds a = new SectionBounds(1.0f, 2.0f, 3.0f, 5.0f, 6.0f, 7.0f);
        assertTrue(a.isValid());
        assertEquals(64.0f, a.volume(), 1e-5f);
        assertEquals(17.0f, a.worldMinX(1), 1e-5f);
        assertEquals(-14.0f, a.worldMinY(-1), 1e-5f);
        assertEquals(35.0f, a.worldMinZ(2), 1e-5f);
        assertEquals(21.0f, a.worldMaxX(1), 1e-5f);

        SectionBounds b = new SectionBounds(0.5f, 4.0f, 2.0f, 8.0f, 10.0f, 4.0f);
        SectionBounds u = a.union(b);
        assertEquals(new SectionBounds(0.5f, 2.0f, 2.0f, 8.0f, 10.0f, 7.0f), u);
    }

    @Test
    void basicPutGetOverwriteRemoveAndSentinelKeys() {
        SectionBoundsRegistry reg = new SectionBoundsRegistry();
        assertEquals(0, reg.size());

        SectionBounds b0 = new SectionBounds(0, 0, 0, 1, 1, 1);
        SectionBounds b1 = new SectionBounds(2, 3, 4, 5, 6, 7);
        SectionBounds bMin = new SectionBounds(1, 1, 1, 8, 8, 8);
        SectionBounds bMax = new SectionBounds(4, 4, 4, 16, 16, 16);

        reg.put(0L, b0);
        reg.put(Long.MIN_VALUE, bMin);
        reg.put(Long.MAX_VALUE, bMax);
        reg.put(-1L, b1);
        assertEquals(4, reg.size());

        assertEquals(b0, reg.get(0L));
        assertEquals(bMin, reg.get(Long.MIN_VALUE));
        assertEquals(bMax, reg.get(Long.MAX_VALUE));
        assertEquals(b1, reg.get(-1L));

        // Overwrite sentinel key
        SectionBounds bMin2 = new SectionBounds(3, 3, 3, 9, 9, 9);
        reg.put(Long.MIN_VALUE, bMin2);
        assertEquals(4, reg.size());
        assertEquals(bMin2, reg.get(Long.MIN_VALUE));

        assertTrue(reg.remove(Long.MIN_VALUE));
        assertFalse(reg.remove(Long.MIN_VALUE));
        assertNull(reg.get(Long.MIN_VALUE));
        assertEquals(3, reg.size());

        // Putting null removes
        reg.put(0L, null);
        assertNull(reg.get(0L));
        assertEquals(2, reg.size());

        reg.clear();
        assertEquals(0, reg.size());
        assertNull(reg.get(-1L));
        assertNull(reg.get(Long.MAX_VALUE));
    }

    @Test
    void heavyInsertDeleteReinsertPreservesBackwardShiftIntegrity() {
        SectionBoundsRegistry reg = new SectionBoundsRegistry();
        int n = 10_000;
        long[] keys = new long[n];
        for (int i = 0; i < n; i++) {
            int sx = (i % 100) - 50;
            int sy = (i / 2500) - 2;
            int sz = ((i / 100) % 25) - 12;
            keys[i] = SectionBoundsRegistry.packSectionPos(sx, sy, sz);
            reg.put(keys[i], i, 0, 0, i + 1, 16, 16);
        }
        assertEquals(n, reg.size());

        // Remove 80% of keys in pseudo-random order
        Random rng = new Random(42L);
        boolean[] removed = new boolean[n];
        for (int i = 0; i < n; i++) {
            if (rng.nextInt(5) != 0) {
                assertTrue(reg.remove(keys[i]), "Failed to remove key index " + i);
                removed[i] = true;
            }
        }

        int expectedRemaining = 0;
        for (int i = 0; i < n; i++) {
            SectionBounds got = reg.get(keys[i]);
            if (removed[i]) {
                assertNull(got, "Removed key still present at " + i);
            } else {
                expectedRemaining++;
                assertNotNull(got, "Surviving key lost after backward-shift deletion at " + i);
                assertEquals((float) i, got.minX());
            }
        }
        assertEquals(expectedRemaining, reg.size());

        // Reinsert all removed keys
        for (int i = 0; i < n; i++) {
            if (removed[i]) {
                reg.put(keys[i], i + 0.5f, 1, 1, i + 1.5f, 15, 15);
            }
        }
        assertEquals(n, reg.size());
        for (int i = 0; i < n; i++) {
            SectionBounds got = reg.get(keys[i]);
            assertNotNull(got);
            assertEquals(removed[i] ? i + 0.5f : (float) i, got.minX());
        }
    }

    @Test
    void concurrentReadersWritersAndEvictorsAreRaceFree() throws Exception {
        SectionBoundsRegistry reg = new SectionBoundsRegistry();
        int threads = 8;
        int keysPerThread = 1000;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                final int tid = t;
                tasks.add(() -> {
                    for (int round = 0; round < 5; round++) {
                        for (int i = 0; i < keysPerThread; i++) {
                            long k = SectionBoundsRegistry.packSectionPos(tid * 100 + (i / 16), round, i % 16);
                            reg.put(k, 1, 2, 3, 10, 11, 12);
                            SectionBounds b = reg.get(k);
                            assertNotNull(b);
                            assertEquals(1.0f, b.minX());
                        }
                        for (int i = 0; i < keysPerThread; i += 2) {
                            long k = SectionBoundsRegistry.packSectionPos(tid * 100 + (i / 16), round, i % 16);
                            reg.remove(k);
                        }
                    }
                    return null;
                });
            }
            for (Future<Void> f : pool.invokeAll(tasks)) {
                f.get();
            }
            // Half of the keys from all 5 rounds across 8 threads remain.
            assertEquals(threads * 5 * (keysPerThread / 2), reg.size());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void zeroAllocGetIntoFillCullSorterAndHasEntriesWorkCorrectly() {
        SectionBoundsRegistry reg = new SectionBoundsRegistry();
        assertFalse(reg.hasEntries());

        float[] out6 = new float[6];
        assertFalse(reg.getInto(1, 2, 3, out6));

        long key = SectionBoundsRegistry.packSectionPos(1, 2, 3);
        reg.put(key, 1.5f, 2.0f, 3.25f, 14.5f, 15.0f, 12.75f);
        assertTrue(reg.hasEntries());

        assertTrue(reg.getInto(1, 2, 3, out6));
        assertArrayEquals(new float[] { 1.5f, 2.0f, 3.25f, 14.5f, 15.0f, 12.75f }, out6, 1e-6f);

        SectionCullSorter sorter = new SectionCullSorter(8);
        long farKey = SectionBoundsRegistry.packSectionPos(10, 0, 0);
        reg.put(farKey, 0.0f, 0.0f, 0.0f, 16.0f, 16.0f, 16.0f);
        assertTrue(reg.fillCullSorter(farKey, sorter, 0, 160.0f, 0.0f, 0.0f, 0.25f));
        assertTrue(reg.fillCullSorter(key, sorter, 1, 16.0f, 32.0f, 48.0f, 0.25f));
        assertEquals(2, sorter.cullAndSort(2, false, 0.0f, 0.0f, 0.0f, 1000.0f, false));
        // Nearer section (slot 1 at ~16..61) must sort before farther section (slot 0 at 160..176)
        assertEquals(1, sorter.getSortedIndex(0));
        assertEquals(0, sorter.getSortedIndex(1));

        // Missing key returns false
        assertFalse(reg.fillCullSorter(SectionBoundsRegistry.packSectionPos(9, 9, 9), sorter, 2, 0, 0, 0, 0));

        reg.clear();
        assertFalse(reg.hasEntries());
        assertFalse(reg.getInto(key, out6));
    }

    @Test
    void neonQuadOptimizerSkipsWhenGreedyMeshingLoadedAndNoBoundsConsumerActive() {
        int neonOnly = BorealiumServices.BIT_ENABLED | BorealiumServices.BIT_NEON_QUAD_OPT;

        // Disabled -> always skips
        assertTrue(NeonQuadOptimizer.shouldSkipSectionOptimization(false, BorealiumServices.BIT_ENABLED, false));
        // Without greedy_meshing -> runs normally
        assertFalse(NeonQuadOptimizer.shouldSkipSectionOptimization(false, neonOnly, false));
        // With greedy_meshing and NO tight-bounds consumer -> skips wasted OPT_BOUNDS_ONLY scan
        assertTrue(NeonQuadOptimizer.shouldSkipSectionOptimization(true, neonOnly, false));
        // With greedy_meshing and tight AABB enabled -> runs to supply bounds
        assertFalse(NeonQuadOptimizer.shouldSkipSectionOptimization(true, neonOnly | BorealiumServices.BIT_TIGHT_AABB_CULL, false));
        // With greedy_meshing and Vulkan Hi-Z enabled -> runs to supply bounds
        assertFalse(NeonQuadOptimizer.shouldSkipSectionOptimization(true, neonOnly | BorealiumServices.BIT_VULKAN_HIZ, false));
        // With greedy_meshing and p2hiz enabled -> runs ONLY when software Hi-Z is actually active
        assertFalse(NeonQuadOptimizer.shouldSkipSectionOptimization(true, neonOnly | BorealiumServices.BIT_P2_HIZ, true));
        assertTrue(NeonQuadOptimizer.shouldSkipSectionOptimization(true, neonOnly | BorealiumServices.BIT_P2_HIZ, false));
    }
}
