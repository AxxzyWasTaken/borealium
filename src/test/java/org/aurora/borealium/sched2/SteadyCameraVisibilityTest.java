package org.aurora.borealium.sched2;

import org.aurora.borealium.mesh.SectionBounds;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class SteadyCameraVisibilityTest {

    @Test
    void visibleSpriteCacheDeduplicatesAndInvalidatesOnGraphOrEpochChange() {
        var cache = new VisibleSpriteCache<String>();
        Object graph1 = new Object();
        Object graph2 = new Object();
        String water = "water";
        String lava = "lava";
        String fire = "fire";

        AtomicInteger collectorRuns = new AtomicInteger();
        List<String> marked = new ArrayList<>();

        // Miss #1: 5 duplicates across sections deduplicated to 2 unique sprites
        cache.forEachUniqueSprite(graph1, 10L, c -> {
            collectorRuns.incrementAndGet();
            c.accept(water);
            c.accept(water);
            c.accept(lava);
            c.accept(water);
            c.accept(lava);
        }, marked::add);

        assertEquals(1, collectorRuns.get());
        assertEquals(2, marked.size());
        assertEquals(2, cache.cachedSpriteCount());
        assertEquals(0, cache.cacheHits());
        assertEquals(1, cache.cacheMisses());

        // Steady-camera hit: zero collector calls, marks only the 2 unique sprites
        marked.clear();
        cache.forEachUniqueSprite(graph1, 10L, c -> collectorRuns.incrementAndGet(), marked::add);
        assertEquals(1, collectorRuns.get());
        assertEquals(2, marked.size());
        assertEquals(1, cache.cacheHits());

        // Epoch bump invalidates even when graph identity stays identical
        marked.clear();
        cache.forEachUniqueSprite(graph1, 11L, c -> {
            collectorRuns.incrementAndGet();
            c.accept(water);
            c.accept(fire);
            c.accept(lava);
        }, marked::add);
        assertEquals(2, collectorRuns.get());
        assertEquals(3, marked.size());
        assertEquals(2, cache.cacheMisses());

        // Graph identity change invalidates immediately
        marked.clear();
        cache.forEachUniqueSprite(graph2, 11L, c -> {
            collectorRuns.incrementAndGet();
            c.accept(fire);
        }, marked::add);
        assertEquals(3, collectorRuns.get());
        assertEquals(List.of(fire), marked);
    }

    @Test
    void rotationCullControllerCoalescesPureRotationAndNeverSkipsSoundnessEvents() {
        var ctrl = new RotationCullController(2);

        // First frame initializes pose bucket -> never skips
        assertFalse(ctrl.shouldSkipRotationCull(true, false, true, 10, 4, -3, false, 192.0f));

        // Pure same-section rotation with valid REGULAR tree -> alternates skip / refresh (50% skip)
        assertTrue(ctrl.shouldSkipRotationCull(true, false, true, 10, 4, -3, false, 192.0f));
        assertFalse(ctrl.shouldSkipRotationCull(true, false, true, 10, 4, -3, false, 192.0f));
        assertTrue(ctrl.shouldSkipRotationCull(true, false, true, 10, 4, -3, false, 192.0f));

        // Camera stops rotating (cameraChanged=false) -> MUST NOT skip so crisp LOCAL tree is built immediately
        assertFalse(ctrl.shouldSkipRotationCull(false, false, true, 10, 4, -3, false, 192.0f));

        // Graph dirty (chunk loaded/rebuilt) -> MUST NOT skip
        assertFalse(ctrl.shouldSkipRotationCull(true, true, true, 10, 4, -3, false, 192.0f));

        // REGULAR tree invalid/missing -> MUST NOT skip
        assertFalse(ctrl.shouldSkipRotationCull(true, false, false, 10, 4, -3, false, 192.0f));

        // Crossing a section boundary -> MUST NOT skip
        assertFalse(ctrl.shouldSkipRotationCull(true, false, true, 11, 4, -3, false, 192.0f));

        // Spectator toggle or fog/search distance change -> MUST NOT skip
        assertFalse(ctrl.shouldSkipRotationCull(true, false, true, 11, 4, -3, true, 192.0f));
        assertFalse(ctrl.shouldSkipRotationCull(true, false, true, 11, 4, -3, true, 256.0f));

        assertEquals(2L, ctrl.skippedTasks());
        assertEquals(8L, ctrl.scheduledTasks());
    }

    @Test
    void inlineTightAabbBypassesStrictInsideAndBlockEntitiesAndCullsBoundarySlivers() {
        // Section (0, 0, 0) has geometry only in bottom slab y=[0..2]
        SectionBounds bottomSlab = new SectionBounds(0.0f, 0.0f, 0.0f, 16.0f, 2.0f, 16.0f);
        // Frustum only accepts boxes overlapping y >= 5.0 (relative to camera at 0,0,0)
        InlineTightAabbTester.AabbTester highFrustum = (minX, minY, minZ, maxX, maxY, maxZ) -> maxY >= 5.0f;

        AtomicInteger testerCalls = new AtomicInteger();
        InlineTightAabbTester.AabbTester countingFrustum = (minX, minY, minZ, maxX, maxY, maxZ) -> {
            testerCalls.incrementAndGet();
            return highFrustum.testAab(minX, minY, minZ, maxX, maxY, maxZ);
        };

        // 1. Strict inside frustum (bit 0 set): immediate bypass, zero frustum test calls
        assertTrue(InlineTightAabbTester.testLeafVisiblePure(
                0, 0, 0, InlineTightAabbTester.INSIDE_FRUSTUM_BIT, false,
                bottomSlab, 0, 0, 0, 0f, 0f, 0f, countingFrustum));
        assertEquals(0, testerCalls.get());

        // 2. Boundary leaf with block entities: conservative keep, zero false clipping
        assertTrue(InlineTightAabbTester.testLeafVisiblePure(
                0, 0, 0, 0, true,
                bottomSlab, 0, 0, 0, 0f, 0f, 0f, countingFrustum));
        assertEquals(0, testerCalls.get());

        // 3. Boundary leaf without block entities: tight slab y=[0..2.0625] < 5.0 -> CULLED!
        assertFalse(InlineTightAabbTester.testLeafVisiblePure(
                0, 0, 0, 0, false,
                bottomSlab, 0, 0, 0, 0f, 0f, 0f, countingFrustum));
        assertEquals(1, testerCalls.get());

        // 4. Conservative epsilon margin keeps sliver right at frustum edge (4.95 + 0.0625 >= 5.0)
        SectionBounds edgeSlab = new SectionBounds(0.0f, 0.0f, 0.0f, 16.0f, 4.95f, 16.0f);
        assertTrue(InlineTightAabbTester.testLeafVisiblePure(
                0, 0, 0, 0, false,
                edgeSlab, 0, 0, 0, 0f, 0f, 0f, countingFrustum));
    }

    @Test
    void renderBatchEpochIsStrictlyMonotonic() {
        long b0 = RenderBatchEpoch.batchEpoch();
        long s0 = RenderBatchEpoch.spriteEpoch();
        assertTrue(RenderBatchEpoch.bumpBatchEpoch() > b0);
        assertTrue(RenderBatchEpoch.bumpSpriteEpoch() > s0);
        long b1 = RenderBatchEpoch.batchEpoch();
        long s1 = RenderBatchEpoch.spriteEpoch();
        RenderBatchEpoch.bumpAll();
        assertTrue(RenderBatchEpoch.batchEpoch() > b1);
        assertTrue(RenderBatchEpoch.spriteEpoch() > s1);
    }
}
