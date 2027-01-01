package org.aurora.borealium.uma;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.uma2.PersistentMappedBufferAccess;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UmaDirectUploaderTest {

    private static final class MockGpuBuffer implements GpuBuffer {
        private final long size;
        private final int usage;
        private final long addr;
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final AtomicBoolean throwOnMap = new AtomicBoolean(false);
        private final AtomicBoolean viewClosed = new AtomicBoolean(false);

        MockGpuBuffer(long size, int usage) {
            this.size = size;
            this.usage = usage;
            this.addr = MemoryUtil.nmemCalloc(1, size);
        }

        void disposeMemory() {
            MemoryUtil.nmemFree(this.addr);
        }

        @Override
        public long size() {
            return this.size;
        }

        @Override
        public int usage() {
            return this.usage;
        }

        @Override
        public boolean isClosed() {
            return this.closed.get();
        }

        @Override
        public void close() {
            this.closed.set(true);
        }

        @Override
        public GpuBufferSlice.MappedView map(long offset, long length, boolean read, boolean write) {
            if (this.throwOnMap.get()) {
                throw new IllegalStateException("Buffer busy or unmappable");
            }
            if (offset < 0 || length < 0 || offset + length > this.size) {
                throw new IllegalArgumentException("Out of range");
            }
            ByteBuffer viewBuf = MemoryUtil.memByteBuffer(this.addr + offset, (int) length);
            return new GpuBufferSlice.MappedView(
                    slice(offset, length),
                    viewBuf,
                    () -> this.viewClosed.set(true)
            );
        }
    }

    @Test
    void uploadsDirectlyToHostWritableUmaBufferAndTracksMetric() {
        MockGpuBuffer dst = new MockGpuBuffer(16384L, GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_VERTEX);
        int payloadLen = 8192;
        ByteBuffer src = MemoryUtil.memAlloc(payloadLen);
        try {
            for (int i = 0; i < payloadLen; i++) {
                src.put(i, (byte) ((i * 7 + 13) & 0xFF));
            }
            long before = BorealiumMetrics.INSTANCE.stagingBytesSaved.get();

            boolean uploaded = UmaDirectUploader.tryDirectUpload(src, dst, 1024L, false, true, true);
            assertTrue(uploaded);
            assertTrue(dst.viewClosed.get(), "MappedView must be closed after direct copy");
            assertEquals(before + payloadLen, BorealiumMetrics.INSTANCE.stagingBytesSaved.get());
            assertEquals(0, src.position());

            for (int i = 0; i < payloadLen; i++) {
                assertEquals((byte) ((i * 7 + 13) & 0xFF), MemoryUtil.memGetByte(dst.addr + 1024L + i));
            }
        } finally {
            MemoryUtil.memFree(src);
            dst.disposeMemory();
        }
    }

    private static final class MockPersistentGpuBuffer implements GpuBuffer, PersistentMappedBufferAccess {
        private final long size;
        private final int usage;
        private final long addr;
        private final AtomicBoolean exposePersistentPtr = new AtomicBoolean(true);
        private final AtomicInteger mapCalls = new AtomicInteger(0);
        private final AtomicBoolean closed = new AtomicBoolean(false);

        MockPersistentGpuBuffer(long size, int usage) {
            this.size = size;
            this.usage = usage;
            this.addr = MemoryUtil.nmemCalloc(1, size);
        }

        void disposeMemory() {
            MemoryUtil.nmemFree(this.addr);
        }

        @Override
        public long borealium$persistentMappedPtr() {
            return this.exposePersistentPtr.get() ? this.addr : 0L;
        }

        @Override
        public int borealium$memoryTypeIndex() {
            return 0;
        }

        @Override
        public long size() {
            return this.size;
        }

        @Override
        public int usage() {
            return this.usage;
        }

        @Override
        public boolean isClosed() {
            return this.closed.get();
        }

        @Override
        public void close() {
            this.closed.set(true);
        }

        @Override
        public GpuBufferSlice.MappedView map(long offset, long length, boolean read, boolean write) {
            this.mapCalls.incrementAndGet();
            ByteBuffer viewBuf = MemoryUtil.memByteBuffer(this.addr + offset, (int) length);
            return new GpuBufferSlice.MappedView(slice(offset, length), viewBuf, () -> {});
        }
    }

    @Test
    void persistentMappedDirectUploadBypassesMapViewAllocationsEntirely() {
        MockPersistentGpuBuffer dst = new MockPersistentGpuBuffer(16384L, GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_VERTEX);
        int payloadLen = 4096;
        ByteBuffer src = MemoryUtil.memAlloc(payloadLen);
        try {
            for (int i = 0; i < payloadLen; i++) {
                src.put(i, (byte) ((i * 13 + 5) & 0xFF));
            }
            long before = BorealiumMetrics.INSTANCE.stagingBytesSaved.get();

            assertTrue(UmaDirectUploader.tryDirectUpload(src, dst, 2048L, false, true, true));
            assertEquals(0, dst.mapCalls.get(),
                    "PersistentMappedBufferAccess fast path must NEVER invoke dst.map()");
            assertEquals(before + payloadLen, BorealiumMetrics.INSTANCE.stagingBytesSaved.get());
            for (int i = 0; i < payloadLen; i++) {
                assertEquals((byte) ((i * 13 + 5) & 0xFF), MemoryUtil.memGetByte(dst.addr + 2048L + i));
            }

            // When persistent ptr is 0, cleanly falls back to dst.map()
            dst.exposePersistentPtr.set(false);
            assertTrue(UmaDirectUploader.tryDirectUpload(src, dst, 8192L, false, true, true));
            assertEquals(1, dst.mapCalls.get(), "Zero persistent pointer must fall back to dst.map()");
            for (int i = 0; i < payloadLen; i++) {
                assertEquals((byte) ((i * 13 + 5) & 0xFF), MemoryUtil.memGetByte(dst.addr + 8192L + i));
            }
        } finally {
            MemoryUtil.memFree(src);
            dst.disposeMemory();
        }
    }

    @Test
    void fallsBackGracefullyForNonMappableBusyClosedOrDiscreteBuffers() {
        MockGpuBuffer nonWritable = new MockGpuBuffer(4096L, GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_VERTEX);
        MockGpuBuffer writable = new MockGpuBuffer(4096L, GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_VERTEX);
        ByteBuffer src = MemoryUtil.memAlloc(512);
        try {
            long before = BorealiumMetrics.INSTANCE.stagingBytesSaved.get();

            assertFalse(UmaDirectUploader.tryDirectUpload(src, nonWritable, 0L, false, true, true));
            assertFalse(UmaDirectUploader.tryDirectUpload(src, writable, 0L, true, true, true));
            assertFalse(UmaDirectUploader.tryDirectUpload(src, writable, 0L, false, false, true));
            assertFalse(UmaDirectUploader.tryDirectUpload(src, writable, 0L, false, true, false));
            assertFalse(UmaDirectUploader.tryDirectUpload(src, writable, 4000L, false, true, true));

            writable.throwOnMap.set(true);
            assertFalse(UmaDirectUploader.tryDirectUpload(src, writable, 0L, false, true, true));

            writable.throwOnMap.set(false);
            writable.close();
            assertFalse(UmaDirectUploader.tryDirectUpload(src, writable, 0L, false, true, true));

            assertEquals(before, BorealiumMetrics.INSTANCE.stagingBytesSaved.get());
        } finally {
            MemoryUtil.memFree(src);
            nonWritable.disposeMemory();
            writable.disposeMemory();
        }
    }
}
