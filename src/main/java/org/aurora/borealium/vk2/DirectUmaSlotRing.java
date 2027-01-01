package org.aurora.borealium.vk2;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.util.vma.VmaAllocationInfo;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkBufferCreateInfo;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.util.Arrays;

/**
 * Per-buffer submission-tracked persistently-mapped UMA ring for race-free zero-copy
 * {@code writeToBuffer} updates.
 *
 * <p>Every slot tracks the highest submission index ({@code slotLastSubmit[s]}) that wrote or
 * bound that slot. A slot may only be reused when {@code slotLastSubmit[s] <= safeCompleted},
 * where {@code safeCompleted = min(completedSubmitIndex, currentSubmitIndex - 1)}. This
 * guarantees both cross-frame safety (no slot read by an in-flight submit is overwritten) and
 * intra-frame safety (multiple writes within one submit receive distinct slots).</p>
 */
public final class DirectUmaSlotRing {
    private static final int REQUIRED_MEMORY_FLAGS =
            VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT
                    | VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT
                    | VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;

    private final long vkBuffer;
    private final long vmaAllocation;
    private final long mappedPtr;
    private final long bufferSize;
    private final long slotStride;
    private final int slotCount;
    private final long[] slotLastSubmit;

    private int activeSlot = -1;
    private int nextCursor = 0;
    private boolean hasSubRangeWrites = false;
    private boolean destroyed = false;

    DirectUmaSlotRing(
            long vkBuffer,
            long vmaAllocation,
            long mappedPtr,
            long bufferSize,
            long slotStride,
            int slotCount
    ) {
        if (vkBuffer == 0L || mappedPtr == 0L || bufferSize <= 0L || slotStride < bufferSize || slotCount < 2) {
            throw new IllegalArgumentException("Invalid DirectUmaSlotRing parameters");
        }
        this.vkBuffer = vkBuffer;
        this.vmaAllocation = vmaAllocation;
        this.mappedPtr = mappedPtr;
        this.bufferSize = bufferSize;
        this.slotStride = slotStride;
        this.slotCount = slotCount;
        this.slotLastSubmit = new long[slotCount];
        Arrays.fill(this.slotLastSubmit, -1L);
    }

    /**
     * Allocates a persistently mapped {@code DEVICE_LOCAL | HOST_VISIBLE | HOST_COHERENT} VMA ring
     * buffer for an eligible {@code VulkanGpuBuffer.Direct}, returning {@code null} if allocation
     * fails.
     */
    public static DirectUmaSlotRing createVmaRing(
            long vmaAllocator,
            int gpuUsage,
            long bufferSize,
            long minUniformBufferOffsetAlignment
    ) {
        return createVmaRing(vmaAllocator, gpuUsage, bufferSize, minUniformBufferOffsetAlignment, 0L);
    }

    public static DirectUmaSlotRing createVmaRing(
            long vmaAllocator,
            int gpuUsage,
            long bufferSize,
            long minUniformBufferOffsetAlignment,
            long minTexelBufferOffsetAlignment
    ) {
        if (vmaAllocator == 0L || !DirectUmaUploads.isEligibleBuffer(gpuUsage, bufferSize)) {
            return null;
        }
        long slotStride = DirectUmaUploads.computeSlotStride(
                bufferSize,
                minUniformBufferOffsetAlignment,
                minTexelBufferOffsetAlignment);
        int slotCount = DirectUmaUploads.computeSlotCount(bufferSize);
        long totalBytes = slotStride * slotCount;
        int vkUsage = DirectUmaUploads.toVkBufferUsageFlags(gpuUsage);

        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferCreateInfo bufInfo = VkBufferCreateInfo.calloc(stack)
                    .sType$Default()
                    .size(totalBytes)
                    .usage(vkUsage)
                    .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE);

            VmaAllocationCreateInfo allocCreateInfo = VmaAllocationCreateInfo.calloc(stack)
                    .usage(Vma.VMA_MEMORY_USAGE_AUTO)
                    .requiredFlags(REQUIRED_MEMORY_FLAGS)
                    .flags(Vma.VMA_ALLOCATION_CREATE_HOST_ACCESS_SEQUENTIAL_WRITE_BIT
                            | Vma.VMA_ALLOCATION_CREATE_MAPPED_BIT);

            LongBuffer pBuf = stack.mallocLong(1);
            PointerBuffer pAlloc = stack.mallocPointer(1);
            VmaAllocationInfo allocInfo = VmaAllocationInfo.calloc(stack);

            int result = Vma.vmaCreateBuffer(vmaAllocator, bufInfo, allocCreateInfo, pBuf, pAlloc, allocInfo);
            if (result != VK10.VK_SUCCESS) {
                return null;
            }
            long buf = pBuf.get(0);
            long alloc = pAlloc.get(0);
            long mapped = allocInfo.pMappedData();
            if (buf == 0L || alloc == 0L || mapped == 0L) {
                if (buf != 0L && alloc != 0L) {
                    Vma.vmaDestroyBuffer(vmaAllocator, buf, alloc);
                }
                return null;
            }
            return new DirectUmaSlotRing(buf, alloc, mapped, bufferSize, slotStride, slotCount);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public boolean isActive() {
        return !destroyed && activeSlot >= 0;
    }

    public boolean isDestroyed() {
        return destroyed;
    }

    public boolean hasSubRangeWrites() {
        return hasSubRangeWrites;
    }

    public long vkBuffer() {
        return vkBuffer;
    }

    public long bufferSize() {
        return bufferSize;
    }

    public long slotStride() {
        return slotStride;
    }

    public int slotCount() {
        return slotCount;
    }

    public int activeSlot() {
        return activeSlot;
    }

    public long activeOffset() {
        return activeSlot >= 0 ? activeSlot * slotStride : 0L;
    }

    public long slotLastSubmit(int slot) {
        return slotLastSubmit[slot];
    }

    /**
     * Finds a free slot whose last submit has already completed on the GPU and is strictly earlier
     * than {@code currentSubmitIndex}, or returns {@code -1} if all slots are still in use.
     */
    int tryAcquireWriteSlot(long currentSubmitIndex, long completedSubmitIndex) {
        if (destroyed) {
            return -1;
        }
        long safeCompleted = Math.min(completedSubmitIndex, currentSubmitIndex - 1L);
        for (int i = 0; i < slotCount; i++) {
            int s = (nextCursor + i) % slotCount;
            if (slotLastSubmit[s] <= safeCompleted) {
                nextCursor = (s + 1) % slotCount;
                return s;
            }
        }
        return -1;
    }

    /**
     * Full-buffer upload into a free slot without mutating {@code data.position()} or
     * {@code data.limit()}.
     */
    public boolean writeFull(ByteBuffer data, long currentSubmitIndex, long completedSubmitIndex) {
        if (destroyed || data == null || data.remaining() != bufferSize) {
            return false;
        }
        int slot = tryAcquireWriteSlot(currentSubmitIndex, completedSubmitIndex);
        if (slot < 0) {
            return false;
        }
        copyBufferPreservingPosition(data, mappedPtr + (slot * slotStride));
        slotLastSubmit[slot] = currentSubmitIndex;
        activeSlot = slot;
        return true;
    }

    /**
     * Prefix upload ({@code offset == 0}, {@code 0 < len <= bufferSize}) into a fresh free slot
     * without mutating {@code data.position()} or {@code data.limit()} and without cloning stale
     * tail bytes from a recycled {@code FrameBufferPool} buffer.
     */
    public boolean writePrefix(ByteBuffer data, long currentSubmitIndex, long completedSubmitIndex) {
        if (destroyed || data == null) {
            return false;
        }
        int len = data.remaining();
        if (len <= 0 || len > bufferSize) {
            return false;
        }
        int slot = tryAcquireWriteSlot(currentSubmitIndex, completedSubmitIndex);
        if (slot < 0) {
            return false;
        }
        copyBufferPreservingPosition(data, mappedPtr + (slot * slotStride));
        slotLastSubmit[slot] = currentSubmitIndex;
        activeSlot = slot;
        return true;
    }

    /**
     * Partial-range overlay onto an already-active ring: clones the active slot into a fresh free
     * slot and overlays {@code data} at {@code dstOffset}, preserving {@code data}'s position and
     * limit.
     */
    public boolean writePartial(long dstOffset, ByteBuffer data, long currentSubmitIndex, long completedSubmitIndex) {
        if (destroyed || activeSlot < 0 || data == null) {
            return false;
        }
        int len = data.remaining();
        if (len <= 0 || dstOffset < 0L || dstOffset + len > bufferSize) {
            return false;
        }
        int slot = tryAcquireWriteSlot(currentSubmitIndex, completedSubmitIndex);
        if (slot < 0) {
            return false;
        }
        long srcBase = mappedPtr + (activeSlot * slotStride);
        long dstBase = mappedPtr + (slot * slotStride);
        MemoryUtil.memCopy(srcBase, dstBase, bufferSize);
        copyBufferPreservingPosition(data, dstBase + dstOffset);
        if (dstOffset > 0L) {
            hasSubRangeWrites = true;
        }
        slotLastSubmit[slot] = currentSubmitIndex;
        activeSlot = slot;
        return true;
    }

    /**
     * Pins the active slot to {@code currentSubmitIndex} whenever a render pass binds this buffer,
     * ensuring persistent buffers (e.g. unchanged projection matrices) cannot be reclaimed while
     * still referenced by an in-flight submission.
     */
    public void markBound(long currentSubmitIndex) {
        if (!destroyed && activeSlot >= 0 && currentSubmitIndex > slotLastSubmit[activeSlot]) {
            slotLastSubmit[activeSlot] = currentSubmitIndex;
        }
    }

    /**
     * Disengages the ring so subsequent binds read the base {@code VkBuffer}. Retains
     * {@code slotLastSubmit[]} timestamps so still-in-flight slots remain protected if the ring
     * is reactivated by a later full write.
     */
    public void deactivate() {
        activeSlot = -1;
    }

    public void destroy(long vmaAllocator) {
        if (destroyed) {
            return;
        }
        destroyed = true;
        activeSlot = -1;
        if (vmaAllocator != 0L && vkBuffer != 0L && vmaAllocation != 0L) {
            Vma.vmaDestroyBuffer(vmaAllocator, vkBuffer, vmaAllocation);
        }
    }

    private static void copyBufferPreservingPosition(ByteBuffer src, long dstAddr) {
        int len = src.remaining();
        if (len <= 0) {
            return;
        }
        if (src.isDirect()) {
            MemoryUtil.memCopy(MemoryUtil.memAddress(src), dstAddr, len);
        } else if (src.hasArray()) {
            byte[] arr = src.array();
            int off = src.arrayOffset() + src.position();
            for (int i = 0; i < len; i++) {
                MemoryUtil.memPutByte(dstAddr + i, arr[off + i]);
            }
        } else {
            int pos = src.position();
            for (int i = 0; i < len; i++) {
                MemoryUtil.memPutByte(dstAddr + i, src.get(pos + i));
            }
        }
    }
}
