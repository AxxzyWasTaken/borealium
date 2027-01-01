package org.aurora.borealium.renderopt;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.UniformType;
import net.caffeinemc.mods.sodium.client.gpu.device.context.DrawContext;
import net.caffeinemc.mods.sodium.client.gpu.device.context.VKIndirectContext;
import net.caffeinemc.mods.sodium.client.gpu.device.context.VKMultiDrawContext;
import net.minecraft.client.renderer.MappableRingBuffer;
import net.minecraft.client.renderer.ShaderDefines;
import org.aurora.borealium.shader.BorealiumShaderOptimizer;
import org.lwjgl.system.MemoryUtil;

import java.util.ArrayDeque;

/**
 * Persistently mapped per-frame-in-flight {@code u_RegionTable[256]} UBO ring buffer (Target #4).
 *
 * <p>Replaces ~43 per-frame {@code vkCmdPushConstants(ox, oy, oz, elapsedMs, regionId)} calls
 * inside Sodium's region draw loop with ONE 8 KiB UBO bind per chunk (up to 256 regions) indexed
 * in the terrain vertex shader via {@code gl_BaseInstance} ({@code firstInstance} on each draw).</p>
 *
 * <p>{@code std140} layout per entry (32 bytes, 256 entries = 8192 bytes &lt;= Vulkan's 16 KiB
 * guaranteed {@code maxUniformBufferRange}, naturally 256 B aligned):
 * <pre>
 *   offset  0..15 : vec4  offset     (ox, oy, oz, 0.0)
 *   offset 16..31 : uvec4 timeAndId  (uint(elapsedMs), uint(regionId), 0, 0)
 * </pre></p>
 */
public final class RegionTableUbo implements AutoCloseable {
    public static final String UNIFORM_NAME = "u_RegionTable";
    public static final int MAX_REGIONS_PER_SLICE = 256;
    public static final int ENTRY_STRIDE_BYTES = 32;
    public static final int SLICE_BYTES = MAX_REGIONS_PER_SLICE * ENTRY_STRIDE_BYTES; // 8192 B
    public static final int INITIAL_SLICES_PER_FRAME = 32; // 256 KiB / frame = up to 8192 regions

    /** Size and {@code firstInstance} field offset of {@code VkDrawIndexedIndirectCommand}. */
    public static final int VK_INDIRECT_CMD_SIZE = 20;
    public static final int VK_INDIRECT_FIRST_INSTANCE_OFFSET = 16;

    /** {@code VkMultiDrawIndexedInfoEXT.SIZEOF / 4} = 3 ints (indexCount, firstIndex, vertexOffset). */
    public static final int VK_MULTIDRAW_INT_STRIDE = 3;

    private static final int RETIRE_DELAY_FRAMES = 4;
    private static final int BUFFER_USAGE =
        GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_HINT_CLIENT_STORAGE;

    private static volatile BindGroupLayout extendedBindGroup;

    private MappableRingBuffer ringBuffer;
    private GpuBufferSlice.MappedView mappedView;
    private long mappedBaseAddress;
    private int sliceCapacity;
    private int usedSlicesThisFrame;
    private boolean usedSinceLastRotate;
    private long frameSerial;

    private final ArrayDeque<RetiredRing> retiredRings = new ArrayDeque<>();

    /** Immutable handle to one 8 KiB slice of the current frame's mapped UBO. */
    public record SliceHandle(GpuBufferSlice gpuSlice, long mappedAddress) {}

    private record RetiredRing(MappableRingBuffer ring, long retireAfterFrame) {}

    /**
     * Returns Sodium's terrain {@link BindGroupLayout} extended with {@code u_RegionTable}.
     */
    public static BindGroupLayout extendedBindGroupLayout() {
        BindGroupLayout current = extendedBindGroup;
        if (current != null) {
            return current;
        }
        synchronized (RegionTableUbo.class) {
            if (extendedBindGroup == null) {
                extendedBindGroup = BindGroupLayout.builder()
                    .withUniform("u_BlockTex", UniformType.COMBINED_IMAGE_SAMPLER)
                    .withUniform("u_Globals", UniformType.UNIFORM_BUFFER)
                    .withUniform("u_SectionTimeInfo", UniformType.TEXEL_BUFFER, GpuFormat.R32_SINT)
                    .withUniform(UNIFORM_NAME, UniformType.UNIFORM_BUFFER)
                    .build();
            }
            return extendedBindGroup;
        }
    }

    /**
     * Returns {@code true} iff {@code pipeline} was compiled with
     * {@link BorealiumShaderOptimizer#DEFINE_REGION_TABLE_UBO} and therefore expects
     * {@code u_RegionTable} + {@code gl_BaseInstance} instead of push constants.
     */
    public static boolean isPipelineUsingRegionTable(RenderPipeline pipeline) {
        if (pipeline == null) {
            return false;
        }
        ShaderDefines defines = pipeline.getShaderDefines();
        return defines != null && defines.flags().contains(BorealiumShaderOptimizer.DEFINE_REGION_TABLE_UBO);
    }

    /**
     * Returns {@code true} iff {@code drawContext} is a Vulkan draw context whose draw batches
     * support per-region {@code firstInstance} indexing ({@code VKIndirectContext} or
     * {@code VKMultiDrawContext}).
     */
    public static boolean supportsDrawContext(DrawContext drawContext) {
        return drawContext instanceof VKIndirectContext || drawContext instanceof VKMultiDrawContext;
    }

    /**
     * Writes one 32-byte {@code std140} {@code BorealiumRegionEntry} directly into native memory.
     */
    public static void writeEntry(
        long sliceBaseAddress,
        int slotIndex,
        float ox,
        float oy,
        float oz,
        int elapsedMs,
        int regionId
    ) {
        long addr = sliceBaseAddress + (long) slotIndex * ENTRY_STRIDE_BYTES;
        MemoryUtil.memPutFloat(addr, ox);
        MemoryUtil.memPutFloat(addr + 4L, oy);
        MemoryUtil.memPutFloat(addr + 8L, oz);
        MemoryUtil.memPutFloat(addr + 12L, 0.0f);
        MemoryUtil.memPutInt(addr + 16L, elapsedMs);
        MemoryUtil.memPutInt(addr + 20L, regionId);
        MemoryUtil.memPutInt(addr + 24L, 0);
        MemoryUtil.memPutInt(addr + 28L, 0);
    }

    /**
     * Patches {@code VkDrawIndexedIndirectCommand.firstInstance} for every draw command in a
     * region's indirect command slice inside {@code VKIndirectContext.mappedView}.
     */
    public static void patchIndirectFirstInstance(
        long indirectMappedBaseAddress,
        long batchOffsetBytes,
        int drawCount,
        int firstInstance
    ) {
        long ptr = indirectMappedBaseAddress + batchOffsetBytes + VK_INDIRECT_FIRST_INSTANCE_OFFSET;
        for (int i = 0; i < drawCount; i++) {
            MemoryUtil.memPutInt(ptr, firstInstance);
            ptr += VK_INDIRECT_CMD_SIZE;
        }
    }

    /**
     * Rotates the ring buffer at most once per frame (called from {@code DefaultChunkRenderer.prepare})
     * and drains any retired older ring buffers whose GPU fences have safely passed.
     */
    public void beginFrame() {
        frameSerial++;
        drainRetiredRings(false);
        if (ringBuffer == null || !usedSinceLastRotate) {
            usedSlicesThisFrame = 0;
            return;
        }
        if (mappedView != null) {
            mappedView.close();
            mappedView = null;
            mappedBaseAddress = 0L;
        }
        ringBuffer.rotate();
        mappedView = ringBuffer.currentBuffer().map(false, true);
        mappedBaseAddress = MemoryUtil.memAddress(mappedView.data());
        usedSlicesThisFrame = 0;
        usedSinceLastRotate = false;
    }

    /**
     * Acquires a fresh 8 KiB (256-region) slice from the current frame's mapped UBO, growing the
     * ring safely (without destroying in-flight buffers) if a mega-frame exceeds current capacity.
     */
    public SliceHandle acquireSlice() {
        if (ringBuffer == null) {
            allocateRing(INITIAL_SLICES_PER_FRAME);
        } else if (usedSlicesThisFrame >= sliceCapacity) {
            growRing(sliceCapacity << 1);
        }
        int sliceIdx = usedSlicesThisFrame++;
        usedSinceLastRotate = true;
        long byteOffset = (long) sliceIdx * SLICE_BYTES;
        GpuBufferSlice gpuSlice = mappedView.slice().slice(byteOffset, SLICE_BYTES);
        return new SliceHandle(gpuSlice, mappedBaseAddress + byteOffset);
    }

    private void allocateRing(int slices) {
        this.sliceCapacity = slices;
        this.ringBuffer = new MappableRingBuffer(
            () -> "Borealium RegionTable UBO",
            BUFFER_USAGE,
            slices * SLICE_BYTES
        );
        this.mappedView = this.ringBuffer.currentBuffer().map(false, true);
        this.mappedBaseAddress = MemoryUtil.memAddress(this.mappedView.data());
        this.usedSlicesThisFrame = 0;
        this.usedSinceLastRotate = false;
    }

    private void growRing(int newSlices) {
        // Retire the old ring buffer without destroying it mid-frame so earlier passes in the
        // same command buffer keep valid VkBuffer handles until RETIRE_DELAY_FRAMES later.
        if (this.mappedView != null) {
            this.mappedView.close();
            this.mappedView = null;
            this.mappedBaseAddress = 0L;
        }
        if (this.ringBuffer != null) {
            this.retiredRings.addLast(new RetiredRing(this.ringBuffer, this.frameSerial + RETIRE_DELAY_FRAMES));
            this.ringBuffer = null;
        }
        allocateRing(newSlices);
    }

    private void drainRetiredRings(boolean forceAll) {
        while (!retiredRings.isEmpty()) {
            RetiredRing head = retiredRings.peekFirst();
            if (!forceAll && frameSerial < head.retireAfterFrame()) {
                break;
            }
            retiredRings.removeFirst();
            try {
                head.ring().close();
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    public void close() {
        if (mappedView != null) {
            try {
                mappedView.close();
            } catch (Throwable ignored) {
            }
            mappedView = null;
            mappedBaseAddress = 0L;
        }
        if (ringBuffer != null) {
            try {
                ringBuffer.close();
            } catch (Throwable ignored) {
            }
            ringBuffer = null;
        }
        sliceCapacity = 0;
        usedSlicesThisFrame = 0;
        usedSinceLastRotate = false;
        drainRetiredRings(true);
    }
}
