package org.aurora.borealium.renderopt;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import net.caffeinemc.mods.sodium.client.render.viewport.CameraTransform;
import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.config.BorealiumConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

final class PreparedPassDrawsAndScratchTest {

    @AfterEach
    void restoreConfig() {
        BorealiumConfig.getInstance().setEnabled(true);
    }

    @Test
    void preparedPassDrawsGrowsPreservesFieldsAndClearsTrailingRefs() {
        PreparedPassDraws draws = new PreparedPassDraws();
        Object listA = new Object();
        Object listB = new Object();

        draws.beginRebuild();
        for (int i = 0; i < 160; i++) {
            GpuBuffer buf = stubGpuBuffer(new AtomicInteger());
            draws.appendEntry(null, buf, buf.slice(), null, i * 16, i * 8, -i * 16, 1000L + i, i + 1);
        }
        draws.finishRebuild(listA, 1L, 10L, false);

        assertEquals(160, draws.count());
        assertTrue(draws.capacity() >= 160);
        assertTrue(draws.isValidFor(listA, 1L, 10L, false));
        assertFalse(draws.isValidFor(listB, 1L, 10L, false));
        assertFalse(draws.isValidFor(listA, 2L, 10L, false));
        assertFalse(draws.isValidFor(listA, 1L, 11L, false));
        assertFalse(draws.isValidFor(listA, 1L, 10L, true));

        assertEquals(159 * 16, draws.originXAt(159));
        assertEquals(159 * 8, draws.originYAt(159));
        assertEquals(-159 * 16, draws.originZAt(159));
        assertEquals(1159L, draws.creationTimeAt(159));
        assertEquals(160, draws.regionIdAt(159));

        // Shrink frame from 160 -> 3 regions and verify trailing references are nulled for GC.
        draws.beginRebuild();
        for (int i = 0; i < 3; i++) {
            GpuBuffer buf = stubGpuBuffer(new AtomicInteger());
            draws.appendEntry(null, buf, buf.slice(), null, i, i, i, 50L + i, i);
        }
        draws.finishRebuild(listB, 2L, 10L, false);

        assertEquals(3, draws.count());
        assertTrue(draws.isValidFor(listB, 2L, 10L, false));
        for (int i = 3; i < 160; i++) {
            assertNull(draws.cachedGeomBufAt(i), "trailing GpuBuffer ref at " + i + " should be cleared");
            assertNull(draws.cachedGeomSliceAt(i), "trailing GpuBufferSlice ref at " + i + " should be cleared");
        }

        draws.invalidateAndClear();
        assertEquals(0, draws.count());
        assertFalse(draws.isValidFor(listB, 2L, 10L, false));
        assertNull(draws.cachedGeomBufAt(0));
        assertNull(draws.cachedGeomSliceAt(0));
    }

    @Test
    void preparedPassDrawsRefreshesGeometrySliceOnArenaResize() {
        AtomicInteger sliceCallsA = new AtomicInteger();
        AtomicInteger sliceCallsB = new AtomicInteger();
        GpuBuffer bufA = stubGpuBuffer(sliceCallsA);
        GpuBuffer bufB = stubGpuBuffer(sliceCallsB);

        PreparedPassDraws draws = new PreparedPassDraws();
        draws.beginRebuild();
        GpuBufferSlice initialSlice = bufA.slice();
        assertEquals(1, sliceCallsA.get());
        draws.appendEntry(null, bufA, initialSlice, null, 0, 0, 0, 0L, 7);
        draws.finishRebuild("list", 1L, 1L, false);

        // Steady frame: same GpuBuffer identity -> zero new slice() calls.
        GpuBufferSlice steady = draws.resolveGeometrySlice(0, bufA);
        assertSame(initialSlice, steady);
        assertEquals(1, sliceCallsA.get());

        // Arena resize: new GpuBuffer instance -> refreshes slice automatically.
        GpuBufferSlice resized = draws.resolveGeometrySlice(0, bufB);
        assertNotNull(resized);
        assertNotSame(initialSlice, resized);
        assertEquals(1, sliceCallsB.get());

        // Subsequent steady frame with resized buffer -> reuses new slice with zero calls.
        GpuBufferSlice steadyAfterResize = draws.resolveGeometrySlice(0, bufB);
        assertSame(resized, steadyAfterResize);
        assertEquals(1, sliceCallsB.get());
    }

    @Test
    void pushConstantScratchWritesExactSodium20ByteLayoutAndIsDoubleFreeSafe() {
        PushConstantScratch scratch = new PushConstantScratch();
        try {
            assertTrue(scratch.isAllocated());
            ByteBuffer buf = scratch.writeRegionConstants(128.0f, -64.0f, 512.0f, 4321, 99);
            assertEquals(0, buf.position());
            assertEquals(PushConstantScratch.SIZE_BYTES, buf.limit());
            assertEquals(PushConstantScratch.SIZE_BYTES, buf.remaining());

            long addr = MemoryUtil.memAddress(buf);
            assertEquals(128.0f, MemoryUtil.memGetFloat(addr));
            assertEquals(-64.0f, MemoryUtil.memGetFloat(addr + 4L));
            assertEquals(512.0f, MemoryUtil.memGetFloat(addr + 8L));
            assertEquals(4321, MemoryUtil.memGetInt(addr + 12L));
            assertEquals(99, MemoryUtil.memGetInt(addr + 16L));

            // Simulate a consumer advancing position; next write must reset position=0, limit=20.
            buf.position(12);
            ByteBuffer buf2 = scratch.writeRegionConstants(-16.0f, 32.0f, 0.0f, 0, 7);
            assertSame(buf, buf2);
            assertEquals(0, buf2.position());
            assertEquals(20, buf2.limit());
            assertEquals(-16.0f, MemoryUtil.memGetFloat(addr));
            assertEquals(32.0f, MemoryUtil.memGetFloat(addr + 4L));
            assertEquals(0.0f, MemoryUtil.memGetFloat(addr + 8L));
            assertEquals(0, MemoryUtil.memGetInt(addr + 12L));
            assertEquals(7, MemoryUtil.memGetInt(addr + 16L));

            // Idempotent free & close.
            scratch.free();
            assertFalse(scratch.isAllocated());
            assertDoesNotThrow(scratch::free);
            assertDoesNotThrow(scratch::close);

            // Lazy re-allocation if accessed after free.
            ByteBuffer reallocated = scratch.writeRegionConstants(1.0f, 2.0f, 3.0f, 4, 5);
            assertTrue(scratch.isAllocated());
            assertEquals(20, reallocated.remaining());
            assertEquals(5, MemoryUtil.memGetInt(MemoryUtil.memAddress(reallocated) + 16L));
        } finally {
            scratch.free();
        }
    }

    @Test
    void cameraTransformCacheReusesExactBitMatchesAndRespectsToggle() {
        CameraTransformCache cache = new CameraTransformCache();

        CameraTransform t1 = cache.resolve(10.5, 64.25, -33.75);
        CameraTransform t2 = cache.resolve(10.5, 64.25, -33.75);
        assertSame(t1, t2);

        // Distinguish +0.0 vs -0.0 bit patterns.
        CameraTransform posZero = cache.resolve(0.0, 0.0, 0.0);
        CameraTransform negZero = cache.resolve(-0.0, 0.0, 0.0);
        assertNotSame(posZero, negZero);

        // Coordinate change allocates fresh transform.
        CameraTransform moved = cache.resolve(10.5, 64.25, -33.5);
        assertNotSame(t1, moved);

        // Static entrypoint honors BorealiumConfig toggle via BorealiumServices.
        BorealiumConfig cfg = BorealiumConfig.getInstance();
        BorealiumServices.setConfig(cfg);
        try {
            cfg.setEnabled(true);
            CameraTransform a = CameraTransformCache.getOrCreate(1.0, 2.0, 3.0);
            CameraTransform b = CameraTransformCache.getOrCreate(1.0, 2.0, 3.0);
            assertSame(a, b);

            cfg.setEnabled(false);
            CameraTransform c = CameraTransformCache.getOrCreate(1.0, 2.0, 3.0);
            CameraTransform d = CameraTransformCache.getOrCreate(1.0, 2.0, 3.0);
            assertNotSame(c, d);
        } finally {
            cfg.setEnabled(true);
            BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
        }
    }

    private static GpuBuffer stubGpuBuffer(AtomicInteger sliceCounter) {
        return (GpuBuffer) Proxy.newProxyInstance(
                GpuBuffer.class.getClassLoader(),
                new Class<?>[] { GpuBuffer.class },
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("slice".equals(name)) {
                        sliceCounter.incrementAndGet();
                        return new GpuBufferSlice((GpuBuffer) proxy, 0L, 64L);
                    }
                    if ("size".equals(name)) {
                        return 64L;
                    }
                    if ("usage".equals(name)) {
                        return 0;
                    }
                    if ("isClosed".equals(name)) {
                        return false;
                    }
                    if ("equals".equals(name)) {
                        return proxy == args[0];
                    }
                    if ("hashCode".equals(name)) {
                        return System.identityHashCode(proxy);
                    }
                    return null;
                });
    }
}
