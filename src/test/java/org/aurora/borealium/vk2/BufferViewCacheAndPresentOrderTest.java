package org.aurora.borealium.vk2;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class BufferViewCacheAndPresentOrderTest {
    @BeforeEach
    void setUp() {
        VulkanFastPathConfig.resetDefaults();
        VulkanFastPathConfig.resetStats();
        VulkanFastPathConfig.statsEnabled = true;
        TexelBufferViewCache.setSgvulkaniteLoadedForTest(false);
        PresentOrderCoordinator.INSTANCE.reset();
    }

    @AfterEach
    void tearDown() {
        VulkanFastPathConfig.statsEnabled = false;
        VulkanFastPathConfig.resetDefaults();
        VulkanFastPathConfig.resetStats();
        TexelBufferViewCache.setSgvulkaniteLoadedForTest(null);
        PresentOrderCoordinator.INSTANCE.reset();
    }

    @Test
    void cachesTexelBufferViewsByTupleAndEvictsLruWithDestroyCallback() {
        TexelBufferViewCache cache = new TexelBufferViewCache(3);
        AtomicLong nextViewHandle = new AtomicLong(1000L);
        List<Long> destroyed = new ArrayList<>();

        long v1 = cache.getOrCreate(10L, 0L, 256L, 37, (b, o, r, f) -> nextViewHandle.incrementAndGet(), destroyed::add);
        long v1Again = cache.getOrCreate(10L, 0L, 256L, 37, (b, o, r, f) -> fail("Expected cache hit"), destroyed::add);
        assertEquals(v1, v1Again);
        assertEquals(1L, VulkanFastPathConfig.STAT_BUFFER_VIEW_CACHE_HITS.get());
        assertEquals(1L, VulkanFastPathConfig.STAT_BUFFER_VIEW_CACHE_MISSES.get());

        // Different offset / format / buffer produce distinct handles
        long v2 = cache.getOrCreate(10L, 256L, 256L, 37, (b, o, r, f) -> nextViewHandle.incrementAndGet(), destroyed::add);
        long v3 = cache.getOrCreate(20L, 0L, 256L, 44, (b, o, r, f) -> nextViewHandle.incrementAndGet(), destroyed::add);
        assertNotEquals(v1, v2);
        assertNotEquals(v1, v3);
        assertEquals(3, cache.size());
        assertTrue(destroyed.isEmpty());

        // Touch v1 so v2 becomes LRU
        assertEquals(v1, cache.get(10L, 0L, 256L, 37));

        // Insert 4th entry -> evicts v2 (LRU), keeps hot v1 and v3
        long v4 = cache.getOrCreate(30L, 0L, 512L, 37, (b, o, r, f) -> nextViewHandle.incrementAndGet(), destroyed::add);
        assertEquals(3, cache.size());
        assertEquals(List.of(v2), destroyed);
        assertEquals(v1, cache.get(10L, 0L, 256L, 37));
        assertEquals(0L, cache.get(10L, 256L, 256L, 37));
        assertEquals(v4, cache.get(30L, 0L, 512L, 37));
    }

    @Test
    void invalidatesSingleBufferOnDestroyAndCleansAllOnDeviceClose() {
        TexelBufferViewCache cache = new TexelBufferViewCache(16);
        List<Long> destroyed = new ArrayList<>();

        cache.put(100L, 0L, 64L, 37, 501L, destroyed::add);
        cache.put(100L, 64L, 64L, 37, 502L, destroyed::add);
        cache.put(200L, 0L, 64L, 37, 503L, destroyed::add);

        int removed = cache.invalidateBuffer(100L, destroyed::add);
        assertEquals(2, removed);
        assertTrue(destroyed.contains(501L));
        assertTrue(destroyed.contains(502L));
        assertFalse(destroyed.contains(503L));
        assertEquals(1, cache.size());
        assertEquals(503L, cache.get(200L, 0L, 64L, 37));

        int closedCount = cache.destroyAll(destroyed::add);
        assertEquals(1, closedCount);
        assertEquals(0, cache.size());
        assertTrue(destroyed.contains(503L));
    }

    @Test
    void automaticallyDefersBufferViewCacheToSgvulkaniteWhenLoaded() {
        TexelBufferViewCache.setSgvulkaniteLoadedForTest(false);
        assertTrue(TexelBufferViewCache.isCacheActive());

        TexelBufferViewCache.setSgvulkaniteLoadedForTest(true);
        assertTrue(TexelBufferViewCache.isDeferredToSgvulkanite());
        assertFalse(TexelBufferViewCache.isCacheActive());
    }

    @Test
    void reordersPresentAheadOfAwaitSubmitCompletionAndPoolReset() {
        PresentOrderCoordinator coordinator = new PresentOrderCoordinator();
        List<String> events = new ArrayList<>();

        // Simulated frame loop: beginPresentWindow -> submit -> present -> completePendingPostSubmit
        coordinator.beginPresentWindow();

        // Inside VulkanCommandEncoder.submit():
        events.add("vkQueueSubmit2KHR(N)");
        if (coordinator.consumeDeferRequest()) {
            coordinator.registerPendingPostSubmit(() -> {
                events.add("awaitSubmitCompletion(N-2)");
                events.add("commandPool.reset()");
                events.add("destroyQueue.rotate()");
            });
        } else {
            fail("Expected defer request to be active");
        }

        // Inside Minecraft.renderFrame():
        events.add("vkQueuePresentKHR(N)");
        coordinator.completePendingPostSubmit();
        // Duplicate failsafe call at RETURN must be idempotent
        coordinator.completePendingPostSubmit();

        assertEquals(
                List.of(
                        "vkQueueSubmit2KHR(N)",
                        "vkQueuePresentKHR(N)",
                        "awaitSubmitCompletion(N-2)",
                        "commandPool.reset()",
                        "destroyQueue.rotate()"
                ),
                events);
        assertFalse(coordinator.hasPendingPostSubmit());
        assertEquals(1L, VulkanFastPathConfig.STAT_PRESENT_BEFORE_WAIT_COUNT.get());
    }

    @Test
    void completesDeferredWaitEvenIfPresentIsSkippedAndRespectsDisableFlag() {
        PresentOrderCoordinator coordinator = new PresentOrderCoordinator();
        List<String> events = new ArrayList<>();

        // Case 1: present() is skipped (e.g., exception or surface lost) -> failsafe completes wait
        coordinator.beginPresentWindow();
        assertTrue(coordinator.consumeDeferRequest());
        coordinator.registerPendingPostSubmit(() -> events.add("deferredWaitAndReset"));
        assertTrue(coordinator.hasPendingPostSubmit());

        // Next encoder command / renderFrame RETURN triggers failsafe
        coordinator.completePendingPostSubmit();
        assertEquals(List.of("deferredWaitAndReset"), events);
        assertFalse(coordinator.hasPendingPostSubmit());

        // Case 2: disabled flag does not defer
        VulkanFastPathConfig.presentBeforeWait = false;
        coordinator.beginPresentWindow();
        assertFalse(coordinator.consumeDeferRequest());
    }

    @Test
    void primitiveTexelBufferViewCacheHandlesManyEntriesCollisionsAndStatsGate() {
        VulkanFastPathConfig.statsEnabled = false;
        VulkanFastPathConfig.resetStats();

        TexelBufferViewCache cache = new TexelBufferViewCache(64);
        AtomicLong nextHandle = new AtomicLong(10_000L);
        List<Long> destroyed = new ArrayList<>();

        // Insert 128 distinct entries into a 64-entry cache -> 64 LRU evictions
        for (int i = 0; i < 128; i++) {
            long buf = (i & 3) + 1L;
            long off = i * 256L;
            long v = cache.getOrCreate(buf, off, 256L, 37, (b, o, r, f) -> nextHandle.incrementAndGet(), destroyed::add);
            assertTrue(v > 10_000L);
        }
        assertEquals(64, cache.size());
        assertEquals(64, destroyed.size());

        // Most recent 64 entries must hit; oldest 64 must miss
        for (int i = 0; i < 64; i++) {
            assertEquals(0L, cache.get((i & 3) + 1L, i * 256L, 256L, 37));
        }
        for (int i = 64; i < 128; i++) {
            assertTrue(cache.get((i & 3) + 1L, i * 256L, 256L, 37) > 10_000L);
        }

        // Invalidate buffer 1 -> removes exactly 16 entries (1/4 of 64)
        int removed = cache.invalidateBuffer(1L, destroyed::add);
        assertEquals(16, removed);
        assertEquals(48, cache.size());

        // With statsEnabled=false, hit/miss counters stay zero
        assertEquals(0L, VulkanFastPathConfig.STAT_BUFFER_VIEW_CACHE_HITS.get());
        assertEquals(0L, VulkanFastPathConfig.STAT_BUFFER_VIEW_CACHE_MISSES.get());
    }
}
