package org.aurora.borealium.uma;

import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UmaNativeMemTest {

    @Test
    void nativeLibraryLoadsCleanly() {
        assertTrue(UmaNative.isNativeAvailable(), "libborealium_native.so should load in JUnit environment");
    }

    @Test
    void streamCopyHandlesAllAlignmentsAndSizesWithoutOverrun() {
        int[] sizes = {0, 1, 15, 63, 64, 255, 256, 4096, 65536, 131072 + 19};
        int[] srcOffsets = {0, 1, 15, 31};
        int[] dstOffsets = {0, 3, 17, 63};

        int maxBuf = 256 * 1024;
        long srcMem = MemoryUtil.nmemCalloc(1, maxBuf);
        long dstMem = MemoryUtil.nmemCalloc(1, maxBuf);
        try {
            for (int len : sizes) {
                for (int sOff : srcOffsets) {
                    for (int dOff : dstOffsets) {
                        if (dOff + len + 16 > maxBuf || sOff + len + 16 > maxBuf) {
                            continue;
                        }
                        for (int i = 0; i < len; i++) {
                            MemoryUtil.memPutByte(srcMem + sOff + i, (byte) ((i * 31 + sOff + dOff) & 0xFF));
                        }
                        MemoryUtil.memSet(dstMem, 0x55, dOff + len + 16L);

                        UmaNative.streamCopy(srcMem + sOff, dstMem + dOff, len);

                        if (dOff > 0) {
                            assertEquals((byte) 0x55, MemoryUtil.memGetByte(dstMem + dOff - 1),
                                    "Leading guard overwritten for len=" + len);
                        }
                        assertEquals((byte) 0x55, MemoryUtil.memGetByte(dstMem + dOff + len),
                                "Trailing guard overwritten for len=" + len);

                        for (int i = 0; i < len; i++) {
                            byte exp = (byte) ((i * 31 + sOff + dOff) & 0xFF);
                            assertEquals(exp, MemoryUtil.memGetByte(dstMem + dOff + i),
                                    "Byte mismatch at i=" + i + " len=" + len + " sOff=" + sOff + " dOff=" + dOff);
                        }
                    }
                }
            }
        } finally {
            MemoryUtil.nmemFree(srcMem);
            MemoryUtil.nmemFree(dstMem);
        }
    }

    @Test
    void streamCopyHandlesOverlappingRangesAndByteBuffersSafely() {
        long mem = MemoryUtil.nmemCalloc(1, 2048L);
        try {
            for (int i = 0; i < 512; i++) {
                MemoryUtil.memPutByte(mem + i, (byte) (i & 0xFF));
            }
            // Forward overlap: copy [0..512) -> [64..576)
            UmaNative.streamCopy(mem, mem + 64L, 512L);
            for (int i = 0; i < 512; i++) {
                assertEquals((byte) (i & 0xFF), MemoryUtil.memGetByte(mem + 64L + i));
            }

            // Direct ByteBuffer with non-zero position must not mutate position
            ByteBuffer direct = MemoryUtil.memAlloc(600);
            try {
                for (int i = 0; i < 600; i++) {
                    direct.put(i, (byte) ((i ^ 0x3C) & 0xFF));
                }
                direct.position(48).limit(560);
                assertTrue(UmaNative.streamCopy(direct, mem + 1024L));
                assertEquals(48, direct.position());
                assertEquals(560, direct.limit());
                for (int i = 0; i < 512; i++) {
                    assertEquals((byte) (((48 + i) ^ 0x3C) & 0xFF), MemoryUtil.memGetByte(mem + 1024L + i));
                }
            } finally {
                MemoryUtil.memFree(direct);
            }

            // Heap ByteBuffer fallback
            byte[] heapBytes = new byte[300];
            for (int i = 0; i < heapBytes.length; i++) {
                heapBytes[i] = (byte) (255 - i);
            }
            ByteBuffer heapBuf = ByteBuffer.wrap(heapBytes, 20, 256);
            assertTrue(UmaNative.streamCopy(heapBuf, mem + 1600L));
            assertEquals(20, heapBuf.position());
            for (int i = 0; i < 256; i++) {
                assertEquals(heapBytes[20 + i], MemoryUtil.memGetByte(mem + 1600L + i));
            }
        } finally {
            MemoryUtil.nmemFree(mem);
        }
    }

    @Test
    void copyOverlapFallbackHandlesLargeOverlappingRangesBothDirections() {
        final int len = 160 * 1024 + 37; // > 64 KiB chunk boundary
        final int shift = 4096 + 13;
        long mem = MemoryUtil.nmemCalloc(1, len + shift + 64L);
        try {
            // Forward overlap: dst > src (must copy backward across multiple 64 KiB chunks)
            for (int i = 0; i < len; i++) {
                MemoryUtil.memPutByte(mem + i, (byte) ((i * 29 + 7) & 0xFF));
            }
            UmaNative.copyOverlapFallback(mem, mem + shift, len);
            for (int i = 0; i < len; i++) {
                byte expected = (byte) ((i * 29 + 7) & 0xFF);
                assertEquals(expected, MemoryUtil.memGetByte(mem + shift + i),
                        "Forward overlap corruption at byte " + i);
            }

            // Backward overlap: dst < src (must copy forward across multiple 64 KiB chunks)
            for (int i = 0; i < len; i++) {
                MemoryUtil.memPutByte(mem + shift + i, (byte) ((i * 17 + 13) & 0xFF));
            }
            UmaNative.copyOverlapFallback(mem + shift, mem, len);
            for (int i = 0; i < len; i++) {
                byte expected = (byte) ((i * 17 + 13) & 0xFF);
                assertEquals(expected, MemoryUtil.memGetByte(mem + i),
                        "Backward overlap corruption at byte " + i);
            }
        } finally {
            MemoryUtil.nmemFree(mem);
        }
    }

    @Test
    void zeroHandlesSmallMediumAndNonTemporalThresholdWithCanaryGuards() {
        int[] sizes = {0, 1, 7, 15, 63, 64, 127, 128, 255, 4096, 65536 + 19, 512 * 1024 + 37};
        int[] offsets = {0, 1, 13, 63, 127};
        int maxBuf = 640 * 1024;
        long mem = MemoryUtil.nmemCalloc(1, maxBuf);
        try {
            for (int len : sizes) {
                for (int off : offsets) {
                    int total = off + len + 32;
                    if (total > maxBuf) {
                        continue;
                    }
                    MemoryUtil.memSet(mem, 0xA5, total);
                    UmaNative.zero(mem + off, len);

                    for (int g = 0; g < off; g++) {
                        assertEquals((byte) 0xA5, MemoryUtil.memGetByte(mem + g),
                                "Leading guard clobbered for len=" + len + " off=" + off);
                    }
                    for (int i = 0; i < len; i++) {
                        assertEquals((byte) 0, MemoryUtil.memGetByte(mem + off + i),
                                "Non-zero byte at i=" + i + " len=" + len + " off=" + off);
                    }
                    for (int g = 0; g < 16; g++) {
                        assertEquals((byte) 0xA5, MemoryUtil.memGetByte(mem + off + len + g),
                                "Trailing guard clobbered for len=" + len + " off=" + off);
                    }
                }
            }
        } finally {
            MemoryUtil.nmemFree(mem);
        }
    }

    @Test
    void zeroWrapperHeapSliceAndAlternatingMisalignedContrastingWorkload() {
        // Test sliced heap ByteBuffer with non-zero arrayOffset AND non-zero position
        byte[] backing = new byte[4096];
        for (int i = 0; i < backing.length; i++) {
            backing[i] = (byte) ((i * 53 + 11) & 0xFF);
        }
        ByteBuffer base = ByteBuffer.wrap(backing, 100, 3000);
        ByteBuffer sliced = base.slice(); // arrayOffset == 100
        sliced.position(37).limit(1037);  // 1000 bytes starting at backing[137]

        long dst = MemoryUtil.nmemCalloc(1, 700 * 1024L);
        long src = MemoryUtil.nmemCalloc(1, 700 * 1024L);
        try {
            MemoryUtil.memSet(dst, 0x77, 1064L);
            assertTrue(UmaNative.streamCopy(sliced, dst + 17L));
            assertEquals(37, sliced.position(), "Heap slice position must not mutate");
            assertEquals(1037, sliced.limit(), "Heap slice limit must not mutate");
            assertEquals((byte) 0x77, MemoryUtil.memGetByte(dst + 16L));
            assertEquals((byte) 0x77, MemoryUtil.memGetByte(dst + 17L + 1000L));
            for (int i = 0; i < 1000; i++) {
                assertEquals(backing[137 + i], MemoryUtil.memGetByte(dst + 17L + i));
            }

            // Contrasting workload: alternate tiny misaligned copies (13B) and large NT-threshold copies (600 KiB)
            int largeLen = 600 * 1024 + 19;
            for (int i = 0; i < largeLen + 32; i++) {
                MemoryUtil.memPutByte(src + i, (byte) ((i * 19 + 3) & 0xFF));
            }
            for (int iter = 0; iter < 16; iter++) {
                int len = (iter & 1) == 0 ? 13 : largeLen;
                int sOff = (iter * 7) & 31;
                int dOff = (iter * 11 + 3) & 31;
                MemoryUtil.memPutByte(dst + dOff + len, (byte) 0xCC);
                UmaNative.streamCopy(src + sOff, dst + dOff, len);
                assertEquals((byte) 0xCC, MemoryUtil.memGetByte(dst + dOff + len));
                assertEquals(MemoryUtil.memGetByte(src + sOff), MemoryUtil.memGetByte(dst + dOff));
                assertEquals(MemoryUtil.memGetByte(src + sOff + len - 1),
                        MemoryUtil.memGetByte(dst + dOff + len - 1));
            }
        } finally {
            MemoryUtil.nmemFree(dst);
            MemoryUtil.nmemFree(src);
        }
    }
}
