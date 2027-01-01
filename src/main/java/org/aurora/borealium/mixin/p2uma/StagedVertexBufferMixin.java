package org.aurora.borealium.mixin.p2uma;

import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.CompactVectorArray;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexSorting;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.device.GpuDevice;
import net.minecraft.client.renderer.StagedVertexBuffer;
import org.aurora.borealium.uma.UmaNative;
import org.aurora.borealium.uma2.PersistentMappedBufferAccess;
import org.aurora.borealium.uma2.UmaHardwareGate;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * UMA Layer 1: On verified single-heap coherent UMA GPUs, upgrades {@code StagedVertexBuffer}'s
 * already {@code GpuFence}-ringed vertex/index pools to include {@code USAGE_MAP_WRITE} (40->42,
 * 72->74) and writes directly into the persistently-mapped Type 1 WC vertex/index buffers,
 * eliminating the intermediate staging buffer acquire, second copy, and GPU transfer barrier.
 *
 * <p>Uses the cached persistent-mapped pointer directly when available to avoid per-upload
 * {@code GpuBufferSlice}/{@code MappedView}/{@code DirectByteBuffer}/{@code OneShotRunnable}
 * allocations. Never reads back from WC buffers; {@code USAGE_MAP_READ} is never set.</p>
 */
@Mixin(StagedVertexBuffer.class)
public abstract class StagedVertexBufferMixin {
    @Unique
    private static final Logger BOREALIUM_LOG = LoggerFactory.getLogger("BorealiumUma");
    @Unique
    private static final AtomicBoolean BOREALIUM_LOGGED_FALLBACK = new AtomicBoolean(false);

    @Shadow
    private static CompactVectorArray decodeSortingPoints(StagedVertexBuffer.Draw draw) {
        throw new AssertionError();
    }

    @ModifyArg(
            method = "<init>(Ljava/util/function/Supplier;I)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/StagedVertexBuffer$GpuBufferPool;<init>(Ljava/util/function/Supplier;I)V",
                    ordinal = 1
            ),
            index = 1
    )
    private int borealium$upgradeVertexPoolUsageForUma(int usage) {
        if (UmaHardwareGate.isSafeCoherentUma()) {
            return usage | GpuBuffer.USAGE_MAP_WRITE;
        }
        return usage;
    }

    @ModifyArg(
            method = "<init>(Ljava/util/function/Supplier;I)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/StagedVertexBuffer$GpuBufferPool;<init>(Ljava/util/function/Supplier;I)V",
                    ordinal = 2
            ),
            index = 1
    )
    private int borealium$upgradeIndexPoolUsageForUma(int usage) {
        if (UmaHardwareGate.isSafeCoherentUma()) {
            return usage | GpuBuffer.USAGE_MAP_WRITE;
        }
        return usage;
    }

    @Unique
    private static void borealium$copyDrawVerticesToAddress(List<StagedVertexBuffer.Draw> draws, long dstBaseAddr) {
        for (int i = 0, n = draws.size(); i < n; i++) {
            StagedVertexBuffer.Draw draw = draws.get(i);
            StagedVertexBufferDrawAccessor acc = (StagedVertexBufferDrawAccessor) draw;
            if (acc.borealium$isEmpty()) {
                continue;
            }
            int writePos = acc.borealium$vertexOffset();
            List<ByteBufferBuilder.Result> slices = acc.borealium$vertexBufferSlices();
            for (int s = 0, sn = slices.size(); s < sn; s++) {
                ByteBuffer src = slices.get(s).byteBuffer();
                int rem = src.remaining();
                if (rem > 0) {
                    UmaNative.streamCopy(src, dstBaseAddr + writePos);
                    writePos += rem;
                }
            }
        }
    }

    @Unique
    private static void borealium$writeSortedIndices(List<StagedVertexBuffer.Draw> draws, ByteBuffer idxDst) {
        for (int i = 0, n = draws.size(); i < n; i++) {
            StagedVertexBuffer.Draw draw = draws.get(i);
            StagedVertexBufferDrawAccessor acc = (StagedVertexBufferDrawAccessor) draw;
            if (acc.borealium$isEmpty()) {
                continue;
            }
            VertexSorting sorting = acc.borealium$quadSorting();
            if (sorting != null) {
                MeshData.SortState sortState = new MeshData.SortState(
                        decodeSortingPoints(draw),
                        acc.borealium$indexType()
                );
                idxDst.position(acc.borealium$indexOffset());
                sortState.writeSortedIndexBuffer(idxDst, sorting);
            }
        }
    }

    @Inject(
            method = "uploadDrawsToBuffers(Lcom/mojang/renderpearl/api/device/GpuDevice;Ljava/util/List;Lcom/mojang/renderpearl/api/buffers/GpuBuffer;Lcom/mojang/renderpearl/api/buffers/GpuBuffer;II)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void borealium$uploadDrawsDirectUma(
            GpuDevice device,
            List<StagedVertexBuffer.Draw> draws,
            GpuBuffer vertexBuffer,
            GpuBuffer indexBuffer,
            int vertexBytes,
            int indexBytes,
            CallbackInfo ci
    ) {
        if (!UmaHardwareGate.isSafeCoherentUma()) {
            return;
        }
        if (vertexBuffer == null || vertexBuffer.isClosed()
                || (vertexBuffer.usage() & GpuBuffer.USAGE_MAP_WRITE) == 0
                || vertexBytes < 0 || vertexBytes > vertexBuffer.size()) {
            return;
        }
        if (indexBuffer != null && indexBytes > 0
                && (indexBuffer.isClosed()
                    || (indexBuffer.usage() & GpuBuffer.USAGE_MAP_WRITE) == 0
                    || indexBytes > indexBuffer.size())) {
            return;
        }

        boolean uploaded = false;
        try {
            // 1. Direct sequential write into persistently-mapped Type 1 WC vertex buffer.
            long vtxPersistentPtr = (vertexBuffer instanceof PersistentMappedBufferAccess acc)
                    ? acc.borealium$persistentMappedPtr()
                    : 0L;
            if (vtxPersistentPtr != 0L) {
                borealium$copyDrawVerticesToAddress(draws, vtxPersistentPtr);
            } else {
                try (GpuBufferSlice.MappedView vtxMapped = vertexBuffer.slice(0L, vertexBytes).map(false, true)) {
                    ByteBuffer dst = vtxMapped.data();
                    long dstBaseAddr = dst.isDirect() ? MemoryUtil.memAddress(dst) : 0L;
                    if (dstBaseAddr != 0L) {
                        borealium$copyDrawVerticesToAddress(draws, dstBaseAddr);
                    } else {
                        for (int i = 0, n = draws.size(); i < n; i++) {
                            StagedVertexBuffer.Draw draw = draws.get(i);
                            StagedVertexBufferDrawAccessor acc = (StagedVertexBufferDrawAccessor) draw;
                            if (acc.borealium$isEmpty()) {
                                continue;
                            }
                            dst.position(acc.borealium$vertexOffset());
                            List<ByteBufferBuilder.Result> slices = acc.borealium$vertexBufferSlices();
                            for (int s = 0, sn = slices.size(); s < sn; s++) {
                                dst.put(slices.get(s).byteBuffer());
                            }
                        }
                    }
                }
            }

            // 2. Direct sequential write into persistently-mapped Type 1 WC index buffer (if sorted quads exist).
            // Sorting centroids are decoded strictly from CPU ByteBufferBuilder slices — NEVER read from WC GPU memory!
            if (indexBuffer != null && indexBytes > 0) {
                long idxPersistentPtr = (indexBuffer instanceof PersistentMappedBufferAccess acc)
                        ? acc.borealium$persistentMappedPtr()
                        : 0L;
                if (idxPersistentPtr != 0L) {
                    borealium$writeSortedIndices(draws, MemoryUtil.memByteBuffer(idxPersistentPtr, indexBytes));
                } else {
                    try (GpuBufferSlice.MappedView idxMapped = indexBuffer.slice(0L, indexBytes).map(false, true)) {
                        borealium$writeSortedIndices(draws, idxMapped.data());
                    }
                }
            }
            uploaded = true;
        } catch (Throwable t) {
            if (BOREALIUM_LOGGED_FALLBACK.compareAndSet(false, true)) {
                BOREALIUM_LOG.warn("UMA direct staged-vertex upload failed; falling back to vanilla staging path", t);
            }
        }

        if (uploaded) {
            // 3. Free CPU vertex data OUTSIDE fallback try/catch so partial free can never fall through to vanilla.
            for (int i = 0, n = draws.size(); i < n; i++) {
                StagedVertexBuffer.Draw draw = draws.get(i);
                StagedVertexBufferDrawAccessor acc = (StagedVertexBufferDrawAccessor) draw;
                if (!acc.borealium$isEmpty()) {
                    acc.borealium$freeVertexData();
                }
            }

            VarHandle.storeStoreFence();
            ci.cancel();
        }
    }
}
