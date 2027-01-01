package org.aurora.borealium.uma;

import org.aurora.borealium.api.BorealiumNative;
import org.aurora.borealium.ffm.NativeFfmBridge;
import org.lwjgl.system.MemoryUtil;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;

/**
 * Hybrid Java 25 {@link MemorySegment#copy} + Panama FFM {@code critical(false)} 128-byte
 * non-temporal streaming copy/zero bridge and UMA host detector.
 *
 * <ul>
 *   <li>Copies {@code < 512 KiB} (or overlapping ranges): pure Java 25 {@link MemorySegment#copy},
 *       inlined directly by C2 into ARM64 NEON vector copy stubs with zero native transition cost
 *       and zero {@code DirectByteBuffer} wrapper allocation even for heap {@link ByteBuffer}s.</li>
 *   <li>Non-overlapping copies {@code >= 512 KiB}: chunked in {@code <= 512 KiB} slices via Panama
 *       FFM {@code critical(false)} {@code borealium_uma_stream_copy_nt128} ({@code 4x ldp q} +
 *       {@code 4x stnp q} + {@code prfm pldl1strm} per 128 B Apple M4 cache line), protecting ZGC TTSP.</li>
 * </ul>
 */
public final class UmaNative {
    public static final int HOST_ARM64 = 1 << 0;
    public static final int HOST_APPLE_SILICON = 1 << 1;
    public static final int HOST_NEON = 1 << 2;
    public static final int HOST_UNIFIED_MEM = 1 << 3;

    /** Threshold above which non-overlapping copies/zeros route to 128-byte non-temporal FFM stores. */
    public static final long NT_COPY_THRESHOLD_BYTES = 512L * 1024L;

    /** Maximum per-call chunk for critical(false) streaming ops (~5 us on M4 Max -> safe ZGC TTSP). */
    private static final long NT_CHUNK_BYTES = 512L * 1024L;

    private UmaNative() {}

    public static boolean isNativeAvailable() {
        return BorealiumNative.ensureLoaded();
    }

    public static int detectUmaHostFlags() {
        if (!isNativeAvailable()) {
            return 0;
        }
        try {
            return nativeDetectUmaHost();
        } catch (UnsatisfiedLinkError e) {
            return 0;
        }
    }

    /**
     * Copies {@code bytes} from {@code srcAddr} to {@code dstAddr}:
     * pure Java 25 {@link MemorySegment#copy} for {@code < 512 KiB} or overlapping ranges;
     * chunked Panama FFM {@code critical(false)} 128-byte non-temporal stores for {@code >= 512 KiB}.
     */
    public static void streamCopy(long srcAddr, long dstAddr, long bytes) {
        if (srcAddr == 0L || dstAddr == 0L || bytes <= 0L || srcAddr == dstAddr) {
            return;
        }
        boolean overlap = rangesOverlap(srcAddr, dstAddr, bytes);
        if (!overlap && bytes >= NT_COPY_THRESHOLD_BYTES && NativeFfmBridge.isUmaNt128Available()) {
            long off = 0L;
            while (off < bytes) {
                long chunk = Math.min(NT_CHUNK_BYTES, bytes - off);
                NativeFfmBridge.umaStreamCopyNt128(
                        MemorySegment.ofAddress(dstAddr + off),
                        MemorySegment.ofAddress(srcAddr + off),
                        chunk
                );
                off += chunk;
            }
            return;
        }

        if (NativeFfmBridge.isMemorySegmentCopySupported()) {
            if (overlap) {
                long lo = Long.compareUnsigned(srcAddr, dstAddr) <= 0 ? srcAddr : dstAddr;
                long hi = Long.compareUnsigned(srcAddr, dstAddr) <= 0 ? dstAddr : srcAddr;
                long span = (hi - lo) + bytes;
                if (span > 0L) {
                    MemorySegment seg = MemorySegment.ofAddress(lo).reinterpret(span);
                    MemorySegment.copy(seg, srcAddr - lo, seg, dstAddr - lo, bytes);
                    return;
                }
            } else {
                MemorySegment src = MemorySegment.ofAddress(srcAddr).reinterpret(bytes);
                MemorySegment dst = MemorySegment.ofAddress(dstAddr).reinterpret(bytes);
                MemorySegment.copy(src, 0L, dst, 0L, bytes);
                return;
            }
        }

        if (isNativeAvailable()) {
            try {
                nativeStreamCopy(srcAddr, dstAddr, bytes);
                return;
            } catch (UnsatisfiedLinkError ignored) {
                // Fall back to LWJGL memory copy below.
            }
        }
        if (overlap) {
            copyOverlapFallback(srcAddr, dstAddr, bytes);
            return;
        }
        MemoryUtil.memCopy(srcAddr, dstAddr, bytes);
    }

    /**
     * Zeroes {@code bytes} at native address {@code dstAddr}:
     * uses chunked Panama FFM {@code critical(false)} 128-byte NEON/AVX2 {@code borealium_uma_zero}
     * for {@code >= 512 KiB} and C2-intrinsified {@link MemorySegment#fill(byte)} for smaller fills.
     */
    public static void zero(long dstAddr, long bytes) {
        if (dstAddr == 0L || bytes <= 0L) {
            return;
        }
        if (bytes >= NT_COPY_THRESHOLD_BYTES && NativeFfmBridge.isUmaZeroAvailable()) {
            long off = 0L;
            while (off < bytes) {
                long chunk = Math.min(NT_CHUNK_BYTES, bytes - off);
                NativeFfmBridge.umaZero(MemorySegment.ofAddress(dstAddr + off), chunk);
                off += chunk;
            }
            return;
        }
        if (NativeFfmBridge.isMemorySegmentCopySupported()) {
            MemorySegment.ofAddress(dstAddr).reinterpret(bytes).fill((byte) 0);
            return;
        }
        MemoryUtil.memSet(dstAddr, 0, bytes);
    }

    /**
     * Overlap-safe chunked memmove fallback used when neither {@link MemorySegment#copy} nor JNI
     * is available. Copies backward in 64 KiB chunks whenever {@code dstAddr > srcAddr} (unsigned)
     * so overlapping ranges larger than 64 KiB never clobber unread source bytes.
     */
    static void copyOverlapFallback(long srcAddr, long dstAddr, long bytes) {
        if (bytes <= 0L || srcAddr == dstAddr) {
            return;
        }
        int chunkCap = (int) Math.min(bytes, 65536L);
        byte[] scratch = new byte[chunkCap];
        if (Long.compareUnsigned(dstAddr, srcAddr) > 0) {
            long rem = bytes;
            while (rem > 0L) {
                int chunk = (int) Math.min(rem, chunkCap);
                long off = rem - chunk;
                MemoryUtil.memByteBuffer(srcAddr + off, chunk).get(0, scratch, 0, chunk);
                MemoryUtil.memByteBuffer(dstAddr + off, chunk).put(0, scratch, 0, chunk);
                rem = off;
            }
        } else {
            long off = 0L;
            while (off < bytes) {
                int chunk = (int) Math.min(bytes - off, chunkCap);
                MemoryUtil.memByteBuffer(srcAddr + off, chunk).get(0, scratch, 0, chunk);
                MemoryUtil.memByteBuffer(dstAddr + off, chunk).put(0, scratch, 0, chunk);
                off += chunk;
            }
        }
    }

    /**
     * Copies remaining bytes from {@code src} into native destination address {@code dstAddr}
     * without mutating {@code src}'s position or limit.
     */
    public static boolean streamCopy(ByteBuffer src, long dstAddr) {
        if (src == null || dstAddr == 0L) {
            return false;
        }
        int remaining = src.remaining();
        if (remaining <= 0) {
            return true;
        }
        if (src.isDirect()) {
            long srcAddr = MemoryUtil.memAddress(src);
            if (srcAddr != 0L) {
                streamCopy(srcAddr, dstAddr, remaining);
                return true;
            }
        }
        if (src.hasArray() && NativeFfmBridge.isMemorySegmentCopySupported()) {
            MemorySegment dstSeg = MemorySegment.ofAddress(dstAddr).reinterpret(remaining);
            MemorySegment.copy(
                    src.array(),
                    src.arrayOffset() + src.position(),
                    dstSeg,
                    ValueLayout.JAVA_BYTE,
                    0L,
                    remaining
            );
            return true;
        }
        ByteBuffer dstView = MemoryUtil.memByteBuffer(dstAddr, remaining);
        dstView.put(src.duplicate());
        return true;
    }

    private static boolean rangesOverlap(long srcAddr, long dstAddr, long len) {
        if (len <= 0L) {
            return false;
        }
        long diff = Long.compareUnsigned(dstAddr, srcAddr) >= 0
                ? (dstAddr - srcAddr)
                : (srcAddr - dstAddr);
        return Long.compareUnsigned(diff, len) < 0;
    }

    public static native void nativeStreamCopy(long srcAddr, long dstAddr, long bytes);

    public static native int nativeDetectUmaHost();
}
