package org.aurora.borealium.vk2;

import java.nio.ByteBuffer;

/**
 * Aligns {@code writeToTexture()} staging uploads to 16-byte addresses and
 * 16-byte row pitches ({@code bufferRowLength} multiple of 4 pixels for
 * {@code RGBA8_UNORM} when {@code width >= 4}) to unlock Honeykrisp's
 * {@code hk_g17p_block_upload_use_vec4} 128-bit coalesced upload kernel.
 *
 * <p>Uses a bounded thread-local direct staging scratch buffer (up to 4 MiB) so
 * repeated unaligned atlas/dynamic texture uploads avoid per-upload native
 * {@code malloc}/{@code free} and GC churn.
 */
public final class TextureUploadAligner {
    public static final long VEC4_STAGING_ALIGNMENT = 16L;
    public static final long DEFAULT_STAGING_ALIGNMENT = 1L;
    public static final int RGBA8_BYTES_PER_PIXEL = 4;
    static final int MAX_REUSABLE_SCRATCH_BYTES = 4 * 1024 * 1024;
    private static final int MAX_REUSABLE_ROW_BYTES = 64 * 1024;

    private static final ThreadLocal<ByteBuffer> SCRATCH_DIRECT = new ThreadLocal<>();
    private static final ThreadLocal<byte[]> SCRATCH_ROW = new ThreadLocal<>();

    private TextureUploadAligner() {
    }

    public static long computeStagingAlignment() {
        return VulkanFastPathConfig.isVec4TextureUploadAlignEnabled()
                ? VEC4_STAGING_ALIGNMENT
                : DEFAULT_STAGING_ALIGNMENT;
    }

    /**
     * Computes the aligned {@code bufferRowLength} (in texels) for {@code VkBufferImageCopy}.
     * Only rounds up to a multiple of 4 when the feature is enabled, the texture format is
     * {@code RGBA8_UNORM}, and {@code width >= 4}.
     */
    public static int computeAlignedRowLength(boolean isRgba8Unorm, int width) {
        if (!VulkanFastPathConfig.isVec4TextureUploadAlignEnabled()
                || !isRgba8Unorm
                || width < 4) {
            return width;
        }
        return (width + 3) & ~3;
    }

    /**
     * Repacks tightly-packed {@code RGBA8_UNORM} pixel rows into a buffer whose row stride
     * matches {@code alignedRowLength} pixels so {@code vkCmdCopyBufferToImage} reads the
     * exact original pixel rows without skew.
     *
     * <p>When {@code alignedRowLength == width}, returns {@code src} untouched (zero-copy).
     * The returned direct buffer for uploads &lt;= 4 MiB is reused per-thread and must be
     * consumed synchronously (as RenderPearl's {@code uploadStaging} does) before the next
     * {@code prepareUploadBuffer} call on the same thread.
     */
    public static ByteBuffer prepareUploadBuffer(
            ByteBuffer src,
            int width,
            int height,
            int alignedRowLength) {
        if (src == null || alignedRowLength <= width || width <= 0 || height <= 0) {
            return src;
        }
        long srcRowBytesLong = (long) width * RGBA8_BYTES_PER_PIXEL;
        long dstRowBytesLong = (long) alignedRowLength * RGBA8_BYTES_PER_PIXEL;
        long requiredSrcBytes = srcRowBytesLong * (long) height;
        long totalDstBytesLong = dstRowBytesLong * (long) height;
        if (srcRowBytesLong > Integer.MAX_VALUE
                || dstRowBytesLong > Integer.MAX_VALUE
                || totalDstBytesLong <= 0L
                || totalDstBytesLong > Integer.MAX_VALUE
                || src.remaining() < requiredSrcBytes) {
            // Unexpected short or oversized buffer: fall back cleanly without modifying layout
            return src;
        }

        int srcRowBytes = (int) srcRowBytesLong;
        int dstRowBytes = (int) dstRowBytesLong;
        int totalDstBytes = (int) totalDstBytesLong;

        ByteBuffer padded = acquireDirectScratch(totalDstBytes);
        byte[] rowScratch = acquireRowScratch(srcRowBytes);
        int basePos = src.position();
        int padBytes = dstRowBytes - srcRowBytes;
        for (int row = 0; row < height; row++) {
            src.position(basePos + row * srcRowBytes);
            src.get(rowScratch, 0, srcRowBytes);
            padded.put(rowScratch, 0, srcRowBytes);
            for (int p = 0; p < padBytes; p++) {
                padded.put((byte) 0);
            }
        }
        src.position(basePos);
        padded.flip();
        if (VulkanFastPathConfig.statsEnabled) {
            VulkanFastPathConfig.STAT_VEC4_TEXTURE_UPLOADS_ALIGNED.incrementAndGet();
        }
        return padded;
    }

    private static ByteBuffer acquireDirectScratch(int neededBytes) {
        if (neededBytes > MAX_REUSABLE_SCRATCH_BYTES) {
            return ByteBuffer.allocateDirect(neededBytes);
        }
        ByteBuffer buf = SCRATCH_DIRECT.get();
        if (buf == null || buf.capacity() < neededBytes) {
            int alloc = Math.min(MAX_REUSABLE_SCRATCH_BYTES, Math.max(neededBytes, 16 * 1024));
            buf = ByteBuffer.allocateDirect(alloc);
            SCRATCH_DIRECT.set(buf);
        }
        buf.clear();
        buf.limit(neededBytes);
        return buf;
    }

    private static byte[] acquireRowScratch(int neededBytes) {
        if (neededBytes > MAX_REUSABLE_ROW_BYTES) {
            return new byte[neededBytes];
        }
        byte[] arr = SCRATCH_ROW.get();
        if (arr == null || arr.length < neededBytes) {
            arr = new byte[Math.min(MAX_REUSABLE_ROW_BYTES, Math.max(neededBytes, 1024))];
            SCRATCH_ROW.set(arr);
        }
        return arr;
    }

    static void clearThreadLocalScratchForTesting() {
        SCRATCH_DIRECT.remove();
        SCRATCH_ROW.remove();
    }
}
