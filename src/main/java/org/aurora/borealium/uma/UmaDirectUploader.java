package org.aurora.borealium.uma;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.uma2.PersistentMappedBufferAccess;
import org.lwjgl.system.MemoryUtil;

import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;

/**
 * Zero-copy UMA upload fast path for host-visible / {@code USAGE_MAP_WRITE} RenderPearl buffers.
 * Falls back cleanly to Sodium's coalesced staging path whenever a buffer is non-UMA, non-mappable,
 * closed, transient, out-of-bounds, or currently busy with queued/in-flight transfers.
 *
 * <p>When the destination implements {@link PersistentMappedBufferAccess} with a live persistent
 * mapped pointer, copies directly to {@code basePtr + dstOffset} with zero {@code MappedView} /
 * {@code DirectByteBuffer} / {@code GpuBufferSlice} / {@code OneShotRunnable} allocations.</p>
 */
public final class UmaDirectUploader {
    private static final ClassValue<Boolean> IS_TRANSIENT_BUFFER = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            return type.getName().contains("TransientGpuBuffer");
        }
    };

    private UmaDirectUploader() {}

    public static boolean tryDirectUpload(
            ByteBuffer src,
            GpuBuffer dst,
            long dstOffset,
            boolean targetBusy
    ) {
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_UMA_ZERO_COPY) == 0) {
            return false;
        }
        return tryDirectUpload(
                src,
                dst,
                dstOffset,
                targetBusy,
                true,
                UmaDetector.isCurrentDeviceUma()
        );
    }

    public static boolean tryDirectUpload(
            ByteBuffer src,
            GpuBuffer dst,
            long dstOffset,
            boolean targetBusy,
            boolean featureEnabled,
            boolean isUma
    ) {
        if (!featureEnabled || !isUma || !canDirectMap(src, dst, dstOffset, targetBusy)) {
            return false;
        }
        int bytes = src.remaining();
        if (bytes <= 0) {
            return false;
        }
        if (dst instanceof PersistentMappedBufferAccess persistent) {
            long basePtr = persistent.borealium$persistentMappedPtr();
            if (basePtr != 0L) {
                if (UmaNative.streamCopy(src, basePtr + dstOffset)) {
                    VarHandle.storeStoreFence();
                    BorealiumMetrics.INSTANCE.stagingBytesSaved.addAndGet(bytes);
                    return true;
                }
            }
        }
        try (GpuBufferSlice.MappedView view = dst.map(dstOffset, bytes, false, true)) {
            if (view == null || view.data() == null) {
                return false;
            }
            ByteBuffer mapped = view.data();
            if (mapped.remaining() < bytes) {
                return false;
            }
            long dstAddr = mapped.isDirect() ? MemoryUtil.memAddress(mapped) : 0L;
            if (dstAddr != 0L) {
                UmaNative.streamCopy(src, dstAddr);
            } else {
                mapped.duplicate().put(src.duplicate());
            }
            VarHandle.storeStoreFence();
            BorealiumMetrics.INSTANCE.stagingBytesSaved.addAndGet(bytes);
            return true;
        } catch (RuntimeException | LinkageError ignored) {
            // Non-mappable, transient, or busy buffer: fall back transparently to staged upload.
            return false;
        }
    }

    public static boolean canDirectMap(
            ByteBuffer src,
            GpuBuffer dst,
            long dstOffset,
            boolean targetBusy
    ) {
        if (src == null || dst == null || targetBusy || dstOffset < 0L) {
            return false;
        }
        int bytes = src.remaining();
        if (bytes <= 0) {
            return false;
        }
        try {
            if (dst.isClosed()) {
                return false;
            }
            if ((dst.usage() & GpuBuffer.USAGE_MAP_WRITE) == 0) {
                return false;
            }
            long dstSize = dst.size();
            if (dstOffset > dstSize || (long) bytes > (dstSize - dstOffset)) {
                return false;
            }
            if (IS_TRANSIENT_BUFFER.get(dst.getClass())) {
                return false;
            }
            return true;
        } catch (RuntimeException ignored) {
            return false;
        }
    }
}
