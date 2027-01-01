package org.aurora.borealium.uma2;

import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class RenderTypeLinearGroupingTest {
    @Test
    void linearGroupingMatchesQuadraticCoverageInLinearTime() {
        final int groupCount = 40;
        final int drawsPerGroup = 5;

        List<List<String>> groups = new ArrayList<>();
        Set<String> vanillaSeen = new LinkedHashSet<>();
        AtomicInteger vanillaCalls = new AtomicInteger();

        Set<String> linearSeen = new LinkedHashSet<>();
        AtomicInteger linearCalls = new AtomicInteger();

        for (int g = 0; g < groupCount; g++) {
            List<String> currentDraws = new ArrayList<>();
            for (int d = 0; d < drawsPerGroup; d++) {
                currentDraws.add("g" + g + "-d" + d);
            }
            groups.add(currentDraws);

            // Vanilla quadratic loop: iterates ALL groups every time
            for (List<String> grp : groups) {
                for (String draw : grp) {
                    vanillaSeen.add(draw);
                    vanillaCalls.incrementAndGet();
                }
            }

            // Fixed linear loop using LinearGroupPreparer.singletonLastIterator
            Iterator<List<String>> it = LinearGroupPreparer.singletonLastIterator(groups);
            while (it.hasNext()) {
                for (String draw : it.next()) {
                    linearSeen.add(draw);
                    linearCalls.incrementAndGet();
                }
            }
        }

        assertEquals(vanillaSeen, linearSeen, "linear grouping must cover the exact same draws as vanilla");
        assertEquals(groupCount * drawsPerGroup, linearCalls.get(), "linear grouping must visit each draw exactly once");
        assertEquals((groupCount * (groupCount + 1) / 2) * drawsPerGroup, vanillaCalls.get());
    }

    @Test
    void glyphScratchMatrixResetsToIdentityAndGuardsReentrancy() {
        Matrix4f m = GlyphRenderCache.acquireIdentityMatrix();
        m.translation(10.0f, 20.0f, 30.0f);
        Matrix4f m2 = GlyphRenderCache.acquireIdentityMatrix();
        assertSame(m, m2);
        assertEquals(new Matrix4f().identity(), m2);

        GlyphRenderCache cache = GlyphRenderCache.currentThreadCache();
        cache.clear();
        Matrix4f first = cache.tryAcquireScratchIdentityMatrix();
        assertNotNull(first);
        first.translation(1.0f, 2.0f, 3.0f);
        assertNull(cache.tryAcquireScratchIdentityMatrix(), "Nested re-entrant acquire must return null");
        cache.releaseScratchMatrix();

        Matrix4f second = cache.tryAcquireScratchIdentityMatrix();
        assertSame(first, second);
        assertEquals(new Matrix4f().identity(), second);
        cache.releaseScratchMatrix();

        assertFalse(GlyphRenderCache.isSafeScratchRenderable(null));
    }
}
