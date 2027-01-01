package org.aurora.borealium.vk2;

import org.aurora.borealium.ffm.NativeFfmBridge;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.EXTMultiDraw;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VKCapabilitiesDevice;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkRect2D;
import org.lwjgl.vulkan.VkViewport;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;

/**
 * Persistent off-heap binary Vulkan command-stream encoder dispatched through a single
 * Java 25 Panama FFM {@code Linker.Option.critical(false)} call into
 * {@code borealium_vk_cmd_stream_execute}.
 *
 * <p>Every packet starts on an 8-byte boundary, has an 8-byte aligned total size, and places
 * all 64-bit Vulkan handles and device offsets on 8-byte boundaries for strict ARM64 safety.
 * The native decoder atomically validates the entire stream before dispatching any command.
 * If native execution ever reports a validation error, all buffered commands are replayed
 * via LWJGL (or the configured fallback sink) in exact order and the runtime fallback latch
 * is tripped so zero draws are ever lost.</p>
 */
public final class NativeCommandStreamEncoder implements AutoCloseable {
    public static final int ABI_VERSION = 2;
    public static final int DEFAULT_STREAM_CAPACITY_BYTES = 32 * 1024;
    public static final int MIN_STREAM_CAPACITY_BYTES = 512;
    public static final int MAX_STREAM_CAPACITY_BYTES = 4 * 1024 * 1024;
    /**
     * System property overriding {@link #CRITICAL_MAX_COMMANDS} for A/B tuning of ZGC TTSP
     * versus critical-downcall batching across coalesced render passes.
     */
    public static final String CRITICAL_MAX_COMMANDS_SYSPROP = "borealium.criticalMaxCommands";
    public static final int DEFAULT_CRITICAL_MAX_COMMANDS = 256;
    public static final int MAX_CRITICAL_MAX_COMMANDS = 4096;

    /**
     * Maximum commands per {@code Linker.Option.critical(false)} downcall so ZGC time-to-safepoint
     * (TTSP) stays tightly bounded while allowing coalesced render passes to flush in a single
     * critical downcall; larger batches or runs with Vulkan debug callbacks enabled automatically
     * dispatch via the normal Panama FFM downcall.
     */
    public static final int CRITICAL_MAX_COMMANDS =
            parseCriticalMaxCommands(System.getProperty(CRITICAL_MAX_COMMANDS_SYSPROP));

    public static int parseCriticalMaxCommands(String property) {
        if (property == null) {
            return DEFAULT_CRITICAL_MAX_COMMANDS;
        }
        String trimmed = property.trim();
        if (trimmed.isEmpty()) {
            return DEFAULT_CRITICAL_MAX_COMMANDS;
        }
        try {
            int parsed = Integer.parseInt(trimmed);
            if (parsed < 0) {
                return 0;
            }
            return Math.min(parsed, MAX_CRITICAL_MAX_COMMANDS);
        } catch (NumberFormatException ignored) {
            return DEFAULT_CRITICAL_MAX_COMMANDS;
        }
    }

    public static final long DISPATCH_TABLE_BYTES = 128L;
    public static final long DISPATCH_OFF_ABI_VERSION = 0L;
    public static final long DISPATCH_OFF_RESERVED = 4L;
    public static final long DISPATCH_OFF_BIND_PIPELINE = 8L;
    public static final long DISPATCH_OFF_BIND_DESCRIPTOR_SETS = 16L;
    public static final long DISPATCH_OFF_PUSH_CONSTANTS = 24L;
    public static final long DISPATCH_OFF_BIND_VERTEX_BUFFERS = 32L;
    public static final long DISPATCH_OFF_BIND_INDEX_BUFFER = 40L;
    public static final long DISPATCH_OFF_SET_VIEWPORT = 48L;
    public static final long DISPATCH_OFF_SET_SCISSOR = 56L;
    public static final long DISPATCH_OFF_DRAW = 64L;
    public static final long DISPATCH_OFF_DRAW_INDEXED = 72L;
    public static final long DISPATCH_OFF_DRAW_INDIRECT = 80L;
    public static final long DISPATCH_OFF_DRAW_INDEXED_INDIRECT = 88L;
    public static final long DISPATCH_OFF_DRAW_INDEXED_INDIRECT_COUNT = 96L;
    public static final long DISPATCH_OFF_PUSH_DESCRIPTOR_SET = 104L;
    public static final long DISPATCH_OFF_DRAW_MULTI_EXT = 112L;
    public static final long DISPATCH_OFF_DRAW_MULTI_INDEXED_EXT = 120L;

    public static final short OP_BIND_PIPELINE = 1;
    public static final short OP_BIND_DESCRIPTOR_SETS = 2;
    public static final short OP_PUSH_CONSTANTS = 3;
    public static final short OP_BIND_VERTEX_BUFFERS = 4;
    public static final short OP_BIND_INDEX_BUFFER = 5;
    public static final short OP_SET_VIEWPORT = 6;
    public static final short OP_SET_SCISSOR = 7;
    public static final short OP_DRAW = 8;
    public static final short OP_DRAW_INDEXED = 9;
    public static final short OP_DRAW_INDIRECT = 10;
    public static final short OP_DRAW_INDEXED_INDIRECT = 11;
    public static final short OP_DRAW_INDEXED_INDIRECT_COUNT = 12;
    public static final short OP_PUSH_DESCRIPTOR_SET = 13;
    public static final short OP_DRAW_MULTI_EXT = 14;
    public static final short OP_DRAW_MULTI_INDEXED_EXT = 15;
    public static final short OP_DRAW_INDEXED_BATCH = 16;

    public static final int ERR_NULL_ARG = -1;
    public static final int ERR_ABI_MISMATCH = -2;
    public static final int ERR_ALIGNMENT = -3;
    public static final int ERR_BOUNDS = -4;
    public static final int ERR_UNKNOWN_OPCODE = -5;
    public static final int ERR_INVALID_PACKET = -6;
    public static final int ERR_NULL_DISPATCH = -7;

    public static final int MAX_DESCRIPTOR_SETS = 16;
    public static final int MAX_DYNAMIC_OFFSETS = 32;
    public static final int MAX_PUSH_CONSTANTS_BYTES = 256;
    public static final int MAX_VERTEX_BINDINGS = 16;
    public static final int MAX_VIEWPORTS = 16;
    public static final int MAX_SCISSORS = 16;
    public static final int MAX_PUSH_DESCRIPTORS = 32;
    public static final int MAX_MULTI_DRAWS = 256;
    public static final int MAX_DRAW_INDEXED_BATCH = 256;

    /**
     * Optional fallback sink invoked when native command-stream execution is unavailable or
     * fails validation, enabling deterministic unit testing of fallback replay.
     */
    @FunctionalInterface
    public interface FallbackReplay {
        int replay(long cmdBufAddr, MemorySegment stream, int byteLen);
    }

    private final Arena arena;
    private final MemorySegment streamSeg;
    private final long streamBaseAddr;
    private final MemorySegment dispatchSeg;
    private final int capacityBytes;
    private final boolean useCriticalDowncall;
    private final boolean nativeUsable;
    private final FallbackReplay fallbackReplay;

    private final boolean hasBindPipeline;
    private final boolean hasBindDescriptorSets;
    private final boolean hasPushConstants;
    private final boolean hasBindVertexBuffers;
    private final boolean hasBindIndexBuffer;
    private final boolean hasSetViewport;
    private final boolean hasSetScissor;
    private final boolean hasDraw;
    private final boolean hasDrawIndexed;
    private final boolean hasDrawIndirect;
    private final boolean hasDrawIndexedIndirect;
    private final boolean hasDrawIndexedIndirectCount;
    private final boolean hasPushDescriptorSet;
    private final boolean hasDrawMultiExt;
    private final boolean hasDrawMultiIndexedExt;

    private long pendingCmdBufAddr;
    private MemorySegment pendingCmdBufSeg = MemorySegment.NULL;
    private VkCommandBuffer pendingVkCmdBuf;
    private int writeOffset;
    private int pendingCommands;
    private boolean closed;

    /**
     * Creates a production encoder bound to a real Vulkan logical device's dispatch pointers.
     */
    public static NativeCommandStreamEncoder createForDevice(VKCapabilitiesDevice caps) {
        if (caps == null || !NativeFfmBridge.isVkCmdStreamAvailable()) {
            return null;
        }
        long drawIndexedIndirectCountPtr = caps.vkCmdDrawIndexedIndirectCount != 0L
                ? caps.vkCmdDrawIndexedIndirectCount
                : caps.vkCmdDrawIndexedIndirectCountKHR;
        long pushDescriptorSetPtr = caps.vkCmdPushDescriptorSet != 0L
                ? caps.vkCmdPushDescriptorSet
                : caps.vkCmdPushDescriptorSetKHR;
        return new NativeCommandStreamEncoder(
                DEFAULT_STREAM_CAPACITY_BYTES,
                true,
                true,
                null,
                caps.vkCmdBindPipeline,
                caps.vkCmdBindDescriptorSets,
                caps.vkCmdPushConstants,
                caps.vkCmdBindVertexBuffers,
                caps.vkCmdBindIndexBuffer,
                caps.vkCmdSetViewport,
                caps.vkCmdSetScissor,
                caps.vkCmdDraw,
                caps.vkCmdDrawIndexed,
                caps.vkCmdDrawIndirect,
                caps.vkCmdDrawIndexedIndirect,
                drawIndexedIndirectCountPtr,
                pushDescriptorSetPtr,
                caps.vkCmdDrawMultiEXT,
                caps.vkCmdDrawMultiIndexedEXT
        );
    }

    /**
     * Creates an encoder with explicit function-pointer addresses (legacy 12-command overload).
     */
    public static NativeCommandStreamEncoder createForTest(
            int capacityBytes,
            boolean useCriticalDowncall,
            boolean forceNativeAvailable,
            FallbackReplay fallbackReplay,
            long pfnBindPipeline,
            long pfnBindDescriptorSets,
            long pfnPushConstants,
            long pfnBindVertexBuffers,
            long pfnBindIndexBuffer,
            long pfnSetViewport,
            long pfnSetScissor,
            long pfnDraw,
            long pfnDrawIndexed,
            long pfnDrawIndirect,
            long pfnDrawIndexedIndirect,
            long pfnDrawIndexedIndirectCount
    ) {
        return createForTest(
                capacityBytes,
                useCriticalDowncall,
                forceNativeAvailable,
                fallbackReplay,
                pfnBindPipeline,
                pfnBindDescriptorSets,
                pfnPushConstants,
                pfnBindVertexBuffers,
                pfnBindIndexBuffer,
                pfnSetViewport,
                pfnSetScissor,
                pfnDraw,
                pfnDrawIndexed,
                pfnDrawIndirect,
                pfnDrawIndexedIndirect,
                pfnDrawIndexedIndirectCount,
                0L,
                0L,
                0L
        );
    }

    /**
     * Creates an encoder with explicit function-pointer addresses for all 15 opcodes and
     * configurable downcall mode for unit testing (pass {@code useCriticalDowncall = false}
     * when using Panama {@code Linker.upcallStub} mock Vulkan functions).
     */
    public static NativeCommandStreamEncoder createForTest(
            int capacityBytes,
            boolean useCriticalDowncall,
            boolean forceNativeAvailable,
            FallbackReplay fallbackReplay,
            long pfnBindPipeline,
            long pfnBindDescriptorSets,
            long pfnPushConstants,
            long pfnBindVertexBuffers,
            long pfnBindIndexBuffer,
            long pfnSetViewport,
            long pfnSetScissor,
            long pfnDraw,
            long pfnDrawIndexed,
            long pfnDrawIndirect,
            long pfnDrawIndexedIndirect,
            long pfnDrawIndexedIndirectCount,
            long pfnPushDescriptorSet,
            long pfnDrawMultiExt,
            long pfnDrawMultiIndexedExt
    ) {
        return new NativeCommandStreamEncoder(
                capacityBytes,
                useCriticalDowncall,
                forceNativeAvailable,
                fallbackReplay,
                pfnBindPipeline,
                pfnBindDescriptorSets,
                pfnPushConstants,
                pfnBindVertexBuffers,
                pfnBindIndexBuffer,
                pfnSetViewport,
                pfnSetScissor,
                pfnDraw,
                pfnDrawIndexed,
                pfnDrawIndirect,
                pfnDrawIndexedIndirect,
                pfnDrawIndexedIndirectCount,
                pfnPushDescriptorSet,
                pfnDrawMultiExt,
                pfnDrawMultiIndexedExt
        );
    }

    private NativeCommandStreamEncoder(
            int capacityBytes,
            boolean useCriticalDowncall,
            boolean allowNative,
            FallbackReplay fallbackReplay,
            long pfnBindPipeline,
            long pfnBindDescriptorSets,
            long pfnPushConstants,
            long pfnBindVertexBuffers,
            long pfnBindIndexBuffer,
            long pfnSetViewport,
            long pfnSetScissor,
            long pfnDraw,
            long pfnDrawIndexed,
            long pfnDrawIndirect,
            long pfnDrawIndexedIndirect,
            long pfnDrawIndexedIndirectCount,
            long pfnPushDescriptorSet,
            long pfnDrawMultiExt,
            long pfnDrawMultiIndexedExt
    ) {
        int clamped = Math.max(MIN_STREAM_CAPACITY_BYTES, Math.min(MAX_STREAM_CAPACITY_BYTES, capacityBytes));
        this.capacityBytes = clamped & ~7;
        this.useCriticalDowncall = useCriticalDowncall;
        this.fallbackReplay = fallbackReplay;

        this.arena = Arena.ofShared();
        this.streamSeg = this.arena.allocate(this.capacityBytes, 64L);
        this.streamBaseAddr = this.streamSeg.address();
        this.dispatchSeg = this.arena.allocate(DISPATCH_TABLE_BYTES, 8L);

        this.dispatchSeg.set(ValueLayout.JAVA_INT, DISPATCH_OFF_ABI_VERSION, ABI_VERSION);
        this.dispatchSeg.set(ValueLayout.JAVA_INT, DISPATCH_OFF_RESERVED, 0);
        this.dispatchSeg.set(ValueLayout.JAVA_LONG, DISPATCH_OFF_BIND_PIPELINE, pfnBindPipeline);
        this.dispatchSeg.set(ValueLayout.JAVA_LONG, DISPATCH_OFF_BIND_DESCRIPTOR_SETS, pfnBindDescriptorSets);
        this.dispatchSeg.set(ValueLayout.JAVA_LONG, DISPATCH_OFF_PUSH_CONSTANTS, pfnPushConstants);
        this.dispatchSeg.set(ValueLayout.JAVA_LONG, DISPATCH_OFF_BIND_VERTEX_BUFFERS, pfnBindVertexBuffers);
        this.dispatchSeg.set(ValueLayout.JAVA_LONG, DISPATCH_OFF_BIND_INDEX_BUFFER, pfnBindIndexBuffer);
        this.dispatchSeg.set(ValueLayout.JAVA_LONG, DISPATCH_OFF_SET_VIEWPORT, pfnSetViewport);
        this.dispatchSeg.set(ValueLayout.JAVA_LONG, DISPATCH_OFF_SET_SCISSOR, pfnSetScissor);
        this.dispatchSeg.set(ValueLayout.JAVA_LONG, DISPATCH_OFF_DRAW, pfnDraw);
        this.dispatchSeg.set(ValueLayout.JAVA_LONG, DISPATCH_OFF_DRAW_INDEXED, pfnDrawIndexed);
        this.dispatchSeg.set(ValueLayout.JAVA_LONG, DISPATCH_OFF_DRAW_INDIRECT, pfnDrawIndirect);
        this.dispatchSeg.set(ValueLayout.JAVA_LONG, DISPATCH_OFF_DRAW_INDEXED_INDIRECT, pfnDrawIndexedIndirect);
        this.dispatchSeg.set(ValueLayout.JAVA_LONG, DISPATCH_OFF_DRAW_INDEXED_INDIRECT_COUNT, pfnDrawIndexedIndirectCount);
        this.dispatchSeg.set(ValueLayout.JAVA_LONG, DISPATCH_OFF_PUSH_DESCRIPTOR_SET, pfnPushDescriptorSet);
        this.dispatchSeg.set(ValueLayout.JAVA_LONG, DISPATCH_OFF_DRAW_MULTI_EXT, pfnDrawMultiExt);
        this.dispatchSeg.set(ValueLayout.JAVA_LONG, DISPATCH_OFF_DRAW_MULTI_INDEXED_EXT, pfnDrawMultiIndexedExt);

        this.hasBindPipeline = pfnBindPipeline != 0L;
        this.hasBindDescriptorSets = pfnBindDescriptorSets != 0L;
        this.hasPushConstants = pfnPushConstants != 0L;
        this.hasBindVertexBuffers = pfnBindVertexBuffers != 0L;
        this.hasBindIndexBuffer = pfnBindIndexBuffer != 0L;
        this.hasSetViewport = pfnSetViewport != 0L;
        this.hasSetScissor = pfnSetScissor != 0L;
        this.hasDraw = pfnDraw != 0L;
        this.hasDrawIndexed = pfnDrawIndexed != 0L;
        this.hasDrawIndirect = pfnDrawIndirect != 0L;
        this.hasDrawIndexedIndirect = pfnDrawIndexedIndirect != 0L;
        this.hasDrawIndexedIndirectCount = pfnDrawIndexedIndirectCount != 0L;
        this.hasPushDescriptorSet = pfnPushDescriptorSet != 0L;
        this.hasDrawMultiExt = pfnDrawMultiExt != 0L;
        this.hasDrawMultiIndexedExt = pfnDrawMultiIndexedExt != 0L;

        this.nativeUsable = allowNative && NativeFfmBridge.isVkCmdStreamAvailable();
    }

    public boolean isNativeUsable() {
        return !closed && nativeUsable;
    }

    public boolean isActive() {
        return !closed
                && nativeUsable
                && VulkanFastPathConfig.isNativeCommandStreamEnabled()
                && !TexelBufferViewCache.isDeferredToSgvulkanite();
    }

    public boolean hasPushDescriptorSetSupport() {
        return hasPushDescriptorSet;
    }

    public boolean hasDrawMultiSupport() {
        return hasDrawMultiExt;
    }

    public boolean hasDrawMultiIndexedSupport() {
        return hasDrawMultiIndexedExt;
    }

    public boolean hasPending() {
        return writeOffset > 0;
    }

    public int pendingBytes() {
        return writeOffset;
    }

    public int pendingCommandCount() {
        return pendingCommands;
    }

    public int capacityBytes() {
        return capacityBytes;
    }

    /** Exposed for low-level native decoder testing. */
    public MemorySegment streamSegment() {
        return streamSeg;
    }

    /** Exposed for low-level native decoder testing. */
    public MemorySegment dispatchTableSegment() {
        return dispatchSeg;
    }

    private static int align8(int value) {
        return (value + 7) & ~7;
    }

    private static boolean isBufferDescriptorType(int descType) {
        return descType == VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER
                || descType == VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER
                || descType == VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC
                || descType == VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER_DYNAMIC;
    }

    private static boolean isImageDescriptorType(int descType) {
        return descType == VK10.VK_DESCRIPTOR_TYPE_SAMPLER
                || descType == VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER
                || descType == VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE
                || descType == VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
    }

    private static boolean isTexelBufferDescriptorType(int descType) {
        return descType == VK10.VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER;
    }

    /**
     * Ensures the encoder is active and has capacity for {@code packetBytes} on {@code cmdBufAddr}.
     * If disabled/unavailable, flushes any previously buffered packets first so callers falling back
     * to LWJGL preserve exact command ordering.
     */
    private int preparePacket(VkCommandBuffer cb, long cmdBufAddr, int packetBytes, boolean fnAvailable) {
        if (cmdBufAddr == 0L || !fnAvailable || !isActive() || packetBytes > capacityBytes) {
            if (writeOffset > 0) {
                flush();
            }
            return -1;
        }
        if (writeOffset > 0 && (pendingCmdBufAddr != cmdBufAddr || (capacityBytes - writeOffset) < packetBytes)) {
            flush();
            // Flushing may have tripped runtimeCmdStreamFallback; re-check before encoding.
            if (!isActive()) {
                return -1;
            }
        }
        if (writeOffset == 0) {
            if (pendingCmdBufAddr != cmdBufAddr) {
                pendingCmdBufAddr = cmdBufAddr;
                pendingCmdBufSeg = MemorySegment.ofAddress(cmdBufAddr);
            }
            pendingVkCmdBuf = cb;
        }
        return writeOffset;
    }

    private void commitPacket(int packetBytes) {
        writeOffset += packetBytes;
        pendingCommands++;
    }

    private void writeHeader(int off, short opcode, int packetBytes) {
        streamSeg.set(ValueLayout.JAVA_SHORT, off, opcode);
        streamSeg.set(ValueLayout.JAVA_SHORT, off + 2L, (short) 0);
        streamSeg.set(ValueLayout.JAVA_INT, off + 4L, packetBytes);
    }

    // =========================================================================
    // Packet encoders (all 15 Vulkan render-pass commands)
    // =========================================================================

    public boolean encodeBindPipeline(VkCommandBuffer cb, int bindPoint, long pipeline) {
        return encodeBindPipelineRaw(cb, cb != null ? cb.address() : 0L, bindPoint, pipeline);
    }

    public boolean encodeBindPipelineRaw(VkCommandBuffer cb, long cbAddr, int bindPoint, long pipeline) {
        final int pktBytes = 24;
        int off = preparePacket(cb, cbAddr, pktBytes, hasBindPipeline);
        if (off < 0) {
            return false;
        }
        writeHeader(off, OP_BIND_PIPELINE, pktBytes);
        streamSeg.set(ValueLayout.JAVA_INT, off + 8L, bindPoint);
        streamSeg.set(ValueLayout.JAVA_INT, off + 12L, 0);
        streamSeg.set(ValueLayout.JAVA_LONG, off + 16L, pipeline);
        commitPacket(pktBytes);
        return true;
    }

    public boolean encodeBindDescriptorSets(
            VkCommandBuffer cb,
            int bindPoint,
            long layout,
            int firstSet,
            long[] descriptorSets,
            int setCount,
            int[] dynamicOffsets,
            int dynCount
    ) {
        return encodeBindDescriptorSetsRaw(
                cb, cb != null ? cb.address() : 0L,
                bindPoint, layout, firstSet, descriptorSets, setCount, dynamicOffsets, dynCount);
    }

    public boolean encodeBindDescriptorSetsRaw(
            VkCommandBuffer cb,
            long cbAddr,
            int bindPoint,
            long layout,
            int firstSet,
            long[] descriptorSets,
            int setCount,
            int[] dynamicOffsets,
            int dynCount
    ) {
        if (descriptorSets == null || setCount < 1 || setCount > MAX_DESCRIPTOR_SETS || setCount > descriptorSets.length
                || dynCount < 0 || dynCount > MAX_DYNAMIC_OFFSETS
                || (dynCount > 0 && (dynamicOffsets == null || dynCount > dynamicOffsets.length))) {
            if (writeOffset > 0) {
                flush();
            }
            return false;
        }
        int dynAligned = align8(dynCount * 4);
        int pktBytes = 32 + (setCount * 8) + dynAligned;
        int off = preparePacket(cb, cbAddr, pktBytes, hasBindDescriptorSets);
        if (off < 0) {
            return false;
        }
        writeHeader(off, OP_BIND_DESCRIPTOR_SETS, pktBytes);
        streamSeg.set(ValueLayout.JAVA_INT, off + 8L, bindPoint);
        streamSeg.set(ValueLayout.JAVA_INT, off + 12L, firstSet);
        streamSeg.set(ValueLayout.JAVA_INT, off + 16L, setCount);
        streamSeg.set(ValueLayout.JAVA_INT, off + 20L, dynCount);
        streamSeg.set(ValueLayout.JAVA_LONG, off + 24L, layout);
        long pos = off + 32L;
        for (int i = 0; i < setCount; i++) {
            streamSeg.set(ValueLayout.JAVA_LONG, pos, descriptorSets[i]);
            pos += 8L;
        }
        for (int i = 0; i < dynCount; i++) {
            streamSeg.set(ValueLayout.JAVA_INT, pos, dynamicOffsets[i]);
            pos += 4L;
        }
        if ((dynCount & 1) != 0) {
            streamSeg.set(ValueLayout.JAVA_INT, pos, 0);
        }
        commitPacket(pktBytes);
        return true;
    }

    public boolean encodePushConstants(
            VkCommandBuffer cb,
            long layout,
            int stageFlags,
            int offset,
            ByteBuffer values
    ) {
        return encodePushConstantsRaw(cb, cb != null ? cb.address() : 0L, layout, stageFlags, offset, values);
    }

    public boolean encodePushConstantsRaw(
            VkCommandBuffer cb,
            long cbAddr,
            long layout,
            int stageFlags,
            int offset,
            ByteBuffer values
    ) {
        if (values == null) {
            if (writeOffset > 0) {
                flush();
            }
            return false;
        }
        int size = values.remaining();
        if (offset < 0 || (offset & 3) != 0 || size < 4 || (size & 3) != 0 || size > MAX_PUSH_CONSTANTS_BYTES
                || ((long) offset + (long) size) > 0xFFFFFFFFL) {
            if (writeOffset > 0) {
                flush();
            }
            return false;
        }
        int alignedPayload = align8(size);
        int pktBytes = 32 + alignedPayload;
        int off = preparePacket(cb, cbAddr, pktBytes, hasPushConstants);
        if (off < 0) {
            return false;
        }
        writeHeader(off, OP_PUSH_CONSTANTS, pktBytes);
        streamSeg.set(ValueLayout.JAVA_INT, off + 8L, stageFlags);
        streamSeg.set(ValueLayout.JAVA_INT, off + 12L, offset);
        streamSeg.set(ValueLayout.JAVA_INT, off + 16L, size);
        streamSeg.set(ValueLayout.JAVA_INT, off + 20L, 0);
        streamSeg.set(ValueLayout.JAVA_LONG, off + 24L, layout);

        long dstOff = off + 32L;
        if (values.isDirect()) {
            MemoryUtil.memCopy(MemoryUtil.memAddress(values), streamBaseAddr + dstOff, size);
        } else if (values.hasArray()) {
            MemorySegment.copy(
                    values.array(),
                    values.arrayOffset() + values.position(),
                    streamSeg,
                    ValueLayout.JAVA_BYTE,
                    dstOff,
                    size);
        } else {
            int pos = values.position();
            for (int i = 0; i < size; i++) {
                streamSeg.set(ValueLayout.JAVA_BYTE, dstOff + i, values.get(pos + i));
            }
        }
        if ((size & 7) != 0) {
            streamSeg.set(ValueLayout.JAVA_INT, dstOff + size, 0);
        }
        commitPacket(pktBytes);
        return true;
    }

    public boolean encodeBindVertexBuffer(VkCommandBuffer cb, int firstBinding, long buffer, long offset) {
        return encodeBindVertexBufferRaw(cb, cb != null ? cb.address() : 0L, firstBinding, buffer, offset);
    }

    public boolean encodeBindVertexBufferRaw(
            VkCommandBuffer cb,
            long cbAddr,
            int firstBinding,
            long buffer,
            long offset
    ) {
        final int pktBytes = 32;
        int off = preparePacket(cb, cbAddr, pktBytes, hasBindVertexBuffers);
        if (off < 0) {
            return false;
        }
        writeHeader(off, OP_BIND_VERTEX_BUFFERS, pktBytes);
        streamSeg.set(ValueLayout.JAVA_INT, off + 8L, firstBinding);
        streamSeg.set(ValueLayout.JAVA_INT, off + 12L, 1);
        streamSeg.set(ValueLayout.JAVA_LONG, off + 16L, buffer);
        streamSeg.set(ValueLayout.JAVA_LONG, off + 24L, offset);
        commitPacket(pktBytes);
        return true;
    }

    public boolean encodeBindVertexBuffers(
            VkCommandBuffer cb,
            int firstBinding,
            LongBuffer buffers,
            LongBuffer offsets
    ) {
        if (buffers == null || offsets == null) {
            if (writeOffset > 0) {
                flush();
            }
            return false;
        }
        int count = buffers.remaining();
        if (count < 1 || count > MAX_VERTEX_BINDINGS || offsets.remaining() != count) {
            if (writeOffset > 0) {
                flush();
            }
            return false;
        }
        int bufPos = buffers.position();
        int offPos = offsets.position();
        if (count == 1) {
            return encodeBindVertexBuffer(cb, firstBinding, buffers.get(bufPos), offsets.get(offPos));
        }
        int pktBytes = 16 + (count * 16);
        int off = preparePacket(cb, cb != null ? cb.address() : 0L, pktBytes, hasBindVertexBuffers);
        if (off < 0) {
            return false;
        }
        writeHeader(off, OP_BIND_VERTEX_BUFFERS, pktBytes);
        streamSeg.set(ValueLayout.JAVA_INT, off + 8L, firstBinding);
        streamSeg.set(ValueLayout.JAVA_INT, off + 12L, count);
        long dstBuf = off + 16L;
        long dstOff = dstBuf + (count * 8L);
        for (int i = 0; i < count; i++) {
            streamSeg.set(ValueLayout.JAVA_LONG, dstBuf + (i * 8L), buffers.get(bufPos + i));
            streamSeg.set(ValueLayout.JAVA_LONG, dstOff + (i * 8L), offsets.get(offPos + i));
        }
        commitPacket(pktBytes);
        return true;
    }

    public boolean encodeBindVertexBuffersRaw(
            VkCommandBuffer cb,
            long cbAddr,
            int firstBinding,
            long[] buffers,
            long[] offsets,
            int count
    ) {
        if (buffers == null || offsets == null || count < 1 || count > MAX_VERTEX_BINDINGS
                || count > buffers.length || count > offsets.length) {
            if (writeOffset > 0) {
                flush();
            }
            return false;
        }
        int pktBytes = 16 + (count * 16);
        int off = preparePacket(cb, cbAddr, pktBytes, hasBindVertexBuffers);
        if (off < 0) {
            return false;
        }
        writeHeader(off, OP_BIND_VERTEX_BUFFERS, pktBytes);
        streamSeg.set(ValueLayout.JAVA_INT, off + 8L, firstBinding);
        streamSeg.set(ValueLayout.JAVA_INT, off + 12L, count);
        long dstBuf = off + 16L;
        long dstOff = dstBuf + (count * 8L);
        for (int i = 0; i < count; i++) {
            streamSeg.set(ValueLayout.JAVA_LONG, dstBuf + (i * 8L), buffers[i]);
            streamSeg.set(ValueLayout.JAVA_LONG, dstOff + (i * 8L), offsets[i]);
        }
        commitPacket(pktBytes);
        return true;
    }

    public boolean encodeBindIndexBuffer(VkCommandBuffer cb, long buffer, long offset, int indexType) {
        return encodeBindIndexBufferRaw(cb, cb != null ? cb.address() : 0L, buffer, offset, indexType);
    }

    public boolean encodeBindIndexBufferRaw(
            VkCommandBuffer cb,
            long cbAddr,
            long buffer,
            long offset,
            int indexType
    ) {
        final int pktBytes = 32;
        int off = preparePacket(cb, cbAddr, pktBytes, hasBindIndexBuffer);
        if (off < 0) {
            return false;
        }
        writeHeader(off, OP_BIND_INDEX_BUFFER, pktBytes);
        streamSeg.set(ValueLayout.JAVA_INT, off + 8L, indexType);
        streamSeg.set(ValueLayout.JAVA_INT, off + 12L, 0);
        streamSeg.set(ValueLayout.JAVA_LONG, off + 16L, buffer);
        streamSeg.set(ValueLayout.JAVA_LONG, off + 24L, offset);
        commitPacket(pktBytes);
        return true;
    }

    public boolean encodeSetViewport(VkCommandBuffer cb, int firstViewport, VkViewport.Buffer viewports) {
        if (viewports == null || VkViewport.SIZEOF != 24) {
            if (writeOffset > 0) {
                flush();
            }
            return false;
        }
        int count = viewports.remaining();
        if (count < 1 || count > MAX_VIEWPORTS) {
            if (writeOffset > 0) {
                flush();
            }
            return false;
        }
        int pktBytes = 16 + (count * 24);
        int off = preparePacket(cb, cb != null ? cb.address() : 0L, pktBytes, hasSetViewport);
        if (off < 0) {
            return false;
        }
        writeHeader(off, OP_SET_VIEWPORT, pktBytes);
        streamSeg.set(ValueLayout.JAVA_INT, off + 8L, firstViewport);
        streamSeg.set(ValueLayout.JAVA_INT, off + 12L, count);
        MemoryUtil.memCopy(viewports.address(), streamBaseAddr + off + 16L, count * 24L);
        commitPacket(pktBytes);
        return true;
    }

    public boolean encodeSetViewportRaw(
            VkCommandBuffer cb,
            long cbAddr,
            int firstViewport,
            float x,
            float y,
            float width,
            float height,
            float minDepth,
            float maxDepth
    ) {
        final int pktBytes = 40;
        int off = preparePacket(cb, cbAddr, pktBytes, hasSetViewport);
        if (off < 0) {
            return false;
        }
        writeHeader(off, OP_SET_VIEWPORT, pktBytes);
        streamSeg.set(ValueLayout.JAVA_INT, off + 8L, firstViewport);
        streamSeg.set(ValueLayout.JAVA_INT, off + 12L, 1);
        streamSeg.set(ValueLayout.JAVA_FLOAT, off + 16L, x);
        streamSeg.set(ValueLayout.JAVA_FLOAT, off + 20L, y);
        streamSeg.set(ValueLayout.JAVA_FLOAT, off + 24L, width);
        streamSeg.set(ValueLayout.JAVA_FLOAT, off + 28L, height);
        streamSeg.set(ValueLayout.JAVA_FLOAT, off + 32L, minDepth);
        streamSeg.set(ValueLayout.JAVA_FLOAT, off + 36L, maxDepth);
        commitPacket(pktBytes);
        return true;
    }

    public boolean encodeSetScissor(VkCommandBuffer cb, int firstScissor, int x, int y, int width, int height) {
        return encodeSetScissorRaw(cb, cb != null ? cb.address() : 0L, firstScissor, x, y, width, height);
    }

    public boolean encodeSetScissorRaw(
            VkCommandBuffer cb,
            long cbAddr,
            int firstScissor,
            int x,
            int y,
            int width,
            int height
    ) {
        if (x < 0 || y < 0 || width < 0 || height < 0) {
            if (writeOffset > 0) {
                flush();
            }
            return false;
        }
        final int pktBytes = 32;
        int off = preparePacket(cb, cbAddr, pktBytes, hasSetScissor);
        if (off < 0) {
            return false;
        }
        writeHeader(off, OP_SET_SCISSOR, pktBytes);
        streamSeg.set(ValueLayout.JAVA_INT, off + 8L, firstScissor);
        streamSeg.set(ValueLayout.JAVA_INT, off + 12L, 1);
        streamSeg.set(ValueLayout.JAVA_INT, off + 16L, x);
        streamSeg.set(ValueLayout.JAVA_INT, off + 20L, y);
        streamSeg.set(ValueLayout.JAVA_INT, off + 24L, width);
        streamSeg.set(ValueLayout.JAVA_INT, off + 28L, height);
        commitPacket(pktBytes);
        return true;
    }

    public boolean encodeDraw(
            VkCommandBuffer cb,
            int vertexCount,
            int instanceCount,
            int firstVertex,
            int firstInstance
    ) {
        return encodeDrawRaw(cb, cb != null ? cb.address() : 0L, vertexCount, instanceCount, firstVertex, firstInstance);
    }

    public boolean encodeDrawRaw(
            VkCommandBuffer cb,
            long cbAddr,
            int vertexCount,
            int instanceCount,
            int firstVertex,
            int firstInstance
    ) {
        final int pktBytes = 24;
        int off = preparePacket(cb, cbAddr, pktBytes, hasDraw);
        if (off < 0) {
            return false;
        }
        writeHeader(off, OP_DRAW, pktBytes);
        streamSeg.set(ValueLayout.JAVA_INT, off + 8L, vertexCount);
        streamSeg.set(ValueLayout.JAVA_INT, off + 12L, instanceCount);
        streamSeg.set(ValueLayout.JAVA_INT, off + 16L, firstVertex);
        streamSeg.set(ValueLayout.JAVA_INT, off + 20L, firstInstance);
        commitPacket(pktBytes);
        return true;
    }

    public boolean encodeDrawIndexed(
            VkCommandBuffer cb,
            int indexCount,
            int instanceCount,
            int firstIndex,
            int vertexOffset,
            int firstInstance
    ) {
        return encodeDrawIndexedRaw(
                cb, cb != null ? cb.address() : 0L, indexCount, instanceCount, firstIndex, vertexOffset, firstInstance);
    }

    public boolean encodeDrawIndexedRaw(
            VkCommandBuffer cb,
            long cbAddr,
            int indexCount,
            int instanceCount,
            int firstIndex,
            int vertexOffset,
            int firstInstance
    ) {
        final int pktBytes = 32;
        int off = preparePacket(cb, cbAddr, pktBytes, hasDrawIndexed);
        if (off < 0) {
            return false;
        }
        writeHeader(off, OP_DRAW_INDEXED, pktBytes);
        streamSeg.set(ValueLayout.JAVA_INT, off + 8L, indexCount);
        streamSeg.set(ValueLayout.JAVA_INT, off + 12L, instanceCount);
        streamSeg.set(ValueLayout.JAVA_INT, off + 16L, firstIndex);
        streamSeg.set(ValueLayout.JAVA_INT, off + 20L, vertexOffset);
        streamSeg.set(ValueLayout.JAVA_INT, off + 24L, firstInstance);
        streamSeg.set(ValueLayout.JAVA_INT, off + 28L, 0);
        commitPacket(pktBytes);
        return true;
    }

    public boolean encodeDrawIndirect(
            VkCommandBuffer cb,
            long buffer,
            long offset,
            int drawCount,
            int stride
    ) {
        return encodeDrawIndirectRaw(cb, cb != null ? cb.address() : 0L, buffer, offset, drawCount, stride);
    }

    public boolean encodeDrawIndirectRaw(
            VkCommandBuffer cb,
            long cbAddr,
            long buffer,
            long offset,
            int drawCount,
            int stride
    ) {
        final int pktBytes = 32;
        int off = preparePacket(cb, cbAddr, pktBytes, hasDrawIndirect);
        if (off < 0) {
            return false;
        }
        writeHeader(off, OP_DRAW_INDIRECT, pktBytes);
        streamSeg.set(ValueLayout.JAVA_INT, off + 8L, drawCount);
        streamSeg.set(ValueLayout.JAVA_INT, off + 12L, stride);
        streamSeg.set(ValueLayout.JAVA_LONG, off + 16L, buffer);
        streamSeg.set(ValueLayout.JAVA_LONG, off + 24L, offset);
        commitPacket(pktBytes);
        return true;
    }

    public boolean encodeDrawIndexedIndirect(
            VkCommandBuffer cb,
            long buffer,
            long offset,
            int drawCount,
            int stride
    ) {
        return encodeDrawIndexedIndirectRaw(cb, cb != null ? cb.address() : 0L, buffer, offset, drawCount, stride);
    }

    public boolean encodeDrawIndexedIndirectRaw(
            VkCommandBuffer cb,
            long cbAddr,
            long buffer,
            long offset,
            int drawCount,
            int stride
    ) {
        final int pktBytes = 32;
        int off = preparePacket(cb, cbAddr, pktBytes, hasDrawIndexedIndirect);
        if (off < 0) {
            return false;
        }
        writeHeader(off, OP_DRAW_INDEXED_INDIRECT, pktBytes);
        streamSeg.set(ValueLayout.JAVA_INT, off + 8L, drawCount);
        streamSeg.set(ValueLayout.JAVA_INT, off + 12L, stride);
        streamSeg.set(ValueLayout.JAVA_LONG, off + 16L, buffer);
        streamSeg.set(ValueLayout.JAVA_LONG, off + 24L, offset);
        commitPacket(pktBytes);
        return true;
    }

    public boolean encodeDrawIndexedIndirectCount(
            VkCommandBuffer cb,
            long buffer,
            long offset,
            long countBuffer,
            long countBufferOffset,
            int maxDrawCount,
            int stride
    ) {
        return encodeDrawIndexedIndirectCountRaw(
                cb, cb != null ? cb.address() : 0L,
                buffer, offset, countBuffer, countBufferOffset, maxDrawCount, stride);
    }

    public boolean encodeDrawIndexedIndirectCountRaw(
            VkCommandBuffer cb,
            long cbAddr,
            long buffer,
            long offset,
            long countBuffer,
            long countBufferOffset,
            int maxDrawCount,
            int stride
    ) {
        final int pktBytes = 48;
        int off = preparePacket(cb, cbAddr, pktBytes, hasDrawIndexedIndirectCount);
        if (off < 0) {
            return false;
        }
        writeHeader(off, OP_DRAW_INDEXED_INDIRECT_COUNT, pktBytes);
        streamSeg.set(ValueLayout.JAVA_INT, off + 8L, maxDrawCount);
        streamSeg.set(ValueLayout.JAVA_INT, off + 12L, stride);
        streamSeg.set(ValueLayout.JAVA_LONG, off + 16L, buffer);
        streamSeg.set(ValueLayout.JAVA_LONG, off + 24L, offset);
        streamSeg.set(ValueLayout.JAVA_LONG, off + 32L, countBuffer);
        streamSeg.set(ValueLayout.JAVA_LONG, off + 40L, countBufferOffset);
        commitPacket(pktBytes);
        return true;
    }

    /**
     * Begins a zero-allocation {@code OP_PUSH_DESCRIPTOR_SET} packet without advancing
     * {@code writeOffset} until {@link #commitPushDescriptorSet(int, int)} is called.
     * Returns the stream byte offset ({@code >= 0}), or {@code -1} if unavailable.
     */
    public int beginPushDescriptorSet(
            VkCommandBuffer cb,
            int bindPoint,
            long layout,
            int set,
            int writeCount
    ) {
        return beginPushDescriptorSetRaw(cb, cb != null ? cb.address() : 0L, bindPoint, layout, set, writeCount);
    }

    public int beginPushDescriptorSetRaw(
            VkCommandBuffer cb,
            long cbAddr,
            int bindPoint,
            long layout,
            int set,
            int writeCount
    ) {
        if (writeCount < 1 || writeCount > MAX_PUSH_DESCRIPTORS) {
            if (writeOffset > 0) {
                flush();
            }
            return -1;
        }
        int pktBytes = 32 + (writeCount * 32);
        int off = preparePacket(cb, cbAddr, pktBytes, hasPushDescriptorSet);
        if (off < 0) {
            return -1;
        }
        writeHeader(off, OP_PUSH_DESCRIPTOR_SET, pktBytes);
        streamSeg.set(ValueLayout.JAVA_INT, off + 8L, bindPoint);
        streamSeg.set(ValueLayout.JAVA_INT, off + 12L, set);
        streamSeg.set(ValueLayout.JAVA_INT, off + 16L, writeCount);
        streamSeg.set(ValueLayout.JAVA_INT, off + 20L, 0);
        streamSeg.set(ValueLayout.JAVA_LONG, off + 24L, layout);
        return off;
    }

    public void writePushDescriptorBuffer(
            int pktOff,
            int writeIndex,
            int dstBinding,
            int descriptorType,
            long buffer,
            long offset,
            long range
    ) {
        long base = pktOff + 32L + (writeIndex * 32L);
        streamSeg.set(ValueLayout.JAVA_INT, base, dstBinding);
        streamSeg.set(ValueLayout.JAVA_INT, base + 4L, descriptorType);
        streamSeg.set(ValueLayout.JAVA_LONG, base + 8L, buffer);
        streamSeg.set(ValueLayout.JAVA_LONG, base + 16L, offset);
        streamSeg.set(ValueLayout.JAVA_LONG, base + 24L, range);
    }

    public void writePushDescriptorImage(
            int pktOff,
            int writeIndex,
            int dstBinding,
            int descriptorType,
            long sampler,
            long imageView,
            int imageLayout
    ) {
        long base = pktOff + 32L + (writeIndex * 32L);
        streamSeg.set(ValueLayout.JAVA_INT, base, dstBinding);
        streamSeg.set(ValueLayout.JAVA_INT, base + 4L, descriptorType);
        streamSeg.set(ValueLayout.JAVA_LONG, base + 8L, sampler);
        streamSeg.set(ValueLayout.JAVA_LONG, base + 16L, imageView);
        streamSeg.set(ValueLayout.JAVA_LONG, base + 24L, Integer.toUnsignedLong(imageLayout));
    }

    public void writePushDescriptorTexelBuffer(
            int pktOff,
            int writeIndex,
            int dstBinding,
            int descriptorType,
            long bufferView
    ) {
        long base = pktOff + 32L + (writeIndex * 32L);
        streamSeg.set(ValueLayout.JAVA_INT, base, dstBinding);
        streamSeg.set(ValueLayout.JAVA_INT, base + 4L, descriptorType);
        streamSeg.set(ValueLayout.JAVA_LONG, base + 8L, bufferView);
        streamSeg.set(ValueLayout.JAVA_LONG, base + 16L, 0L);
        streamSeg.set(ValueLayout.JAVA_LONG, base + 24L, 0L);
    }

    public void commitPushDescriptorSet(int pktOff, int writeCount) {
        if (pktOff != writeOffset || writeCount < 1 || writeCount > MAX_PUSH_DESCRIPTORS) {
            throw new IllegalStateException("Invalid push-descriptor commit state: pktOff="
                    + pktOff + " writeOffset=" + writeOffset + " writeCount=" + writeCount);
        }
        commitPacket(32 + (writeCount * 32));
    }

    public void abortPushDescriptorSet() {
        if (writeOffset == 0) {
            pendingVkCmdBuf = null;
        }
    }

    public boolean encodeDrawMultiEXT(
            VkCommandBuffer cb,
            int drawCount,
            long pVertexInfoAddr,
            int instanceCount,
            int firstInstance,
            int stride
    ) {
        return encodeDrawMultiEXTRaw(
                cb, cb != null ? cb.address() : 0L,
                drawCount, pVertexInfoAddr, instanceCount, firstInstance, stride);
    }

    public boolean encodeDrawMultiEXTRaw(
            VkCommandBuffer cb,
            long cbAddr,
            int drawCount,
            long pVertexInfoAddr,
            int instanceCount,
            int firstInstance,
            int stride
    ) {
        if (drawCount == 0) {
            return isActive() && hasDrawMultiExt;
        }
        if (drawCount < 0 || drawCount > MAX_MULTI_DRAWS || pVertexInfoAddr == 0L
                || stride < 8 || (stride & 3) != 0) {
            if (writeOffset > 0) {
                flush();
            }
            return false;
        }
        int pktBytes = 24 + (drawCount * 8);
        int off = preparePacket(cb, cbAddr, pktBytes, hasDrawMultiExt);
        if (off < 0) {
            return false;
        }
        writeHeader(off, OP_DRAW_MULTI_EXT, pktBytes);
        streamSeg.set(ValueLayout.JAVA_INT, off + 8L, drawCount);
        streamSeg.set(ValueLayout.JAVA_INT, off + 12L, instanceCount);
        streamSeg.set(ValueLayout.JAVA_INT, off + 16L, firstInstance);
        streamSeg.set(ValueLayout.JAVA_INT, off + 20L, 0);

        long dstAddr = streamBaseAddr + off + 24L;
        if (stride == 8) {
            MemoryUtil.memCopy(pVertexInfoAddr, dstAddr, drawCount * 8L);
        } else {
            long s = pVertexInfoAddr;
            long d = dstAddr;
            for (int i = 0; i < drawCount; i++) {
                MemoryUtil.memPutInt(d, MemoryUtil.memGetInt(s));
                MemoryUtil.memPutInt(d + 4L, MemoryUtil.memGetInt(s + 4L));
                s += stride;
                d += 8L;
            }
        }
        commitPacket(pktBytes);
        return true;
    }

    public boolean encodeDrawMultiIndexedEXT(
            VkCommandBuffer cb,
            int drawCount,
            long pIndexInfoAddr,
            int instanceCount,
            int firstInstance,
            int stride,
            long pVertexOffsetAddr
    ) {
        return encodeDrawMultiIndexedEXTRaw(
                cb, cb != null ? cb.address() : 0L,
                drawCount, pIndexInfoAddr, instanceCount, firstInstance, stride, pVertexOffsetAddr);
    }

    public boolean encodeDrawMultiIndexedEXTRaw(
            VkCommandBuffer cb,
            long cbAddr,
            int drawCount,
            long pIndexInfoAddr,
            int instanceCount,
            int firstInstance,
            int stride,
            long pVertexOffsetAddr
    ) {
        if (drawCount == 0) {
            return isActive() && hasDrawMultiIndexedExt;
        }
        if (drawCount < 0 || drawCount > MAX_MULTI_DRAWS || pIndexInfoAddr == 0L
                || stride < 12 || (stride & 3) != 0) {
            if (writeOffset > 0) {
                flush();
            }
            return false;
        }
        int payloadBytes = drawCount * 12;
        int pktBytes = 32 + align8(payloadBytes);
        int off = preparePacket(cb, cbAddr, pktBytes, hasDrawMultiIndexedExt);
        if (off < 0) {
            return false;
        }
        int hasVertexOffset = pVertexOffsetAddr != 0L ? 1 : 0;
        int vertexOffset = pVertexOffsetAddr != 0L ? MemoryUtil.memGetInt(pVertexOffsetAddr) : 0;

        writeHeader(off, OP_DRAW_MULTI_INDEXED_EXT, pktBytes);
        streamSeg.set(ValueLayout.JAVA_INT, off + 8L, drawCount);
        streamSeg.set(ValueLayout.JAVA_INT, off + 12L, instanceCount);
        streamSeg.set(ValueLayout.JAVA_INT, off + 16L, firstInstance);
        streamSeg.set(ValueLayout.JAVA_INT, off + 20L, hasVertexOffset);
        streamSeg.set(ValueLayout.JAVA_INT, off + 24L, vertexOffset);
        streamSeg.set(ValueLayout.JAVA_INT, off + 28L, 0);

        long dstAddr = streamBaseAddr + off + 32L;
        if (stride == 12) {
            MemoryUtil.memCopy(pIndexInfoAddr, dstAddr, payloadBytes);
        } else {
            long s = pIndexInfoAddr;
            long d = dstAddr;
            for (int i = 0; i < drawCount; i++) {
                MemoryUtil.memPutInt(d, MemoryUtil.memGetInt(s));
                MemoryUtil.memPutInt(d + 4L, MemoryUtil.memGetInt(s + 4L));
                MemoryUtil.memPutInt(d + 8L, MemoryUtil.memGetInt(s + 8L));
                s += stride;
                d += 12L;
            }
        }
        if ((drawCount & 1) != 0) {
            streamSeg.set(ValueLayout.JAVA_INT, off + 32L + payloadBytes, 0);
        }
        commitPacket(pktBytes);
        return true;
    }

    /**
     * Encodes {@code drawCount} indexed draws from an off-heap array of 20-byte
     * {@code VkDrawIndexedIndirectCommand} entries ({@code indexCount, instanceCount, firstIndex,
     * vertexOffset, firstInstance}). When {@code VK_EXT_multi_draw} is available and
     * {@link DirectTerrainDraws#isTerrainMultiDrawEnabled()} is {@code true}, contiguous runs with
     * {@code instanceCount == 1 && firstInstance == 0} emit {@link #OP_DRAW_MULTI_INDEXED_EXT}
     * (packing each draw into 12-byte {@code VkMultiDrawIndexedInfoEXT}
     * {@code {firstIndex, indexCount, vertexOffset}}, chunked at {@link #MAX_MULTI_DRAWS});
     * otherwise falls back to {@link #OP_DRAW_INDEXED_BATCH}.
     */
    public boolean encodeDrawIndexedBatchFromIndirect(VkCommandBuffer cb, long pCommandsAddr, int drawCount) {
        return encodeDrawIndexedBatchFromIndirectRaw(
                cb, cb != null ? cb.address() : 0L, pCommandsAddr, drawCount);
    }

    public boolean encodeDrawIndexedBatchFromIndirectRaw(
            VkCommandBuffer cb,
            long cbAddr,
            long pCommandsAddr,
            int drawCount
    ) {
        return encodeDrawIndexedBatchFromIndirectRaw(
                cb, cbAddr, pCommandsAddr, drawCount, DirectTerrainDraws.isTerrainMultiDrawEnabled());
    }

    public boolean encodeDrawIndexedBatchFromIndirectRaw(
            VkCommandBuffer cb,
            long cbAddr,
            long pCommandsAddr,
            int drawCount,
            boolean preferMultiDrawExt
    ) {
        boolean useMultiDraw = preferMultiDrawExt && hasDrawMultiIndexedExt;
        if (drawCount == 0) {
            return isActive() && (useMultiDraw || hasDrawIndexed);
        }
        if (drawCount < 0 || pCommandsAddr == 0L || cbAddr == 0L || (!useMultiDraw && !hasDrawIndexed) || !isActive()) {
            if (writeOffset > 0) {
                flush();
            }
            return false;
        }
        int maxMultiPerPacket = Math.min(MAX_MULTI_DRAWS, (capacityBytes - 32) / 12);
        int maxBatchPerPacket = Math.min(MAX_DRAW_INDEXED_BATCH, (capacityBytes - 16) / 20);
        if ((!useMultiDraw || maxMultiPerPacket < 1) && (!hasDrawIndexed || maxBatchPerPacket < 1)) {
            if (writeOffset > 0) {
                flush();
            }
            return false;
        }
        int emitted = 0;
        while (emitted < drawCount) {
            if (useMultiDraw && maxMultiPerPacket >= 1) {
                int limit = Math.min(drawCount - emitted, maxMultiPerPacket);
                int multiRun = 0;
                long scan = pCommandsAddr + (emitted * 20L);
                while (multiRun < limit) {
                    if (MemoryUtil.memGetInt(scan + 4L) != 1 || MemoryUtil.memGetInt(scan + 16L) != 0) {
                        break;
                    }
                    multiRun++;
                    scan += 20L;
                }
                if (multiRun > 0) {
                    int payloadBytes = multiRun * 12;
                    int pktBytes = 32 + align8(payloadBytes);
                    int off = preparePacket(cb, cbAddr, pktBytes, hasDrawMultiIndexedExt);
                    if (off < 0) {
                        return finishRemainingIndirectViaLwjgl(cb, pCommandsAddr, emitted, drawCount);
                    }
                    writeHeader(off, OP_DRAW_MULTI_INDEXED_EXT, pktBytes);
                    streamSeg.set(ValueLayout.JAVA_INT, off + 8L, multiRun);
                    streamSeg.set(ValueLayout.JAVA_INT, off + 12L, 1);
                    streamSeg.set(ValueLayout.JAVA_INT, off + 16L, 0);
                    streamSeg.set(ValueLayout.JAVA_INT, off + 20L, 0);
                    streamSeg.set(ValueLayout.JAVA_INT, off + 24L, 0);
                    streamSeg.set(ValueLayout.JAVA_INT, off + 28L, 0);
                    long s = pCommandsAddr + (emitted * 20L);
                    long d = streamBaseAddr + off + 32L;
                    for (int i = 0; i < multiRun; i++) {
                        int indexCount = MemoryUtil.memGetInt(s);
                        int firstIndex = MemoryUtil.memGetInt(s + 8L);
                        int vertexOffset = MemoryUtil.memGetInt(s + 12L);
                        MemoryUtil.memPutInt(d, firstIndex);
                        MemoryUtil.memPutInt(d + 4L, indexCount);
                        MemoryUtil.memPutInt(d + 8L, vertexOffset);
                        s += 20L;
                        d += 12L;
                    }
                    if ((multiRun & 1) != 0) {
                        streamSeg.set(ValueLayout.JAVA_INT, off + 32L + payloadBytes, 0);
                    }
                    commitPacket(pktBytes);
                    emitted += multiRun;
                    continue;
                }
            }

            if (!hasDrawIndexed || maxBatchPerPacket < 1) {
                if (writeOffset > 0) {
                    flush();
                }
                return finishRemainingIndirectViaLwjgl(cb, pCommandsAddr, emitted, drawCount);
            }
            int limit = Math.min(drawCount - emitted, maxBatchPerPacket);
            int chunk;
            if (useMultiDraw && maxMultiPerPacket >= 1) {
                chunk = 0;
                long scan = pCommandsAddr + (emitted * 20L);
                while (chunk < limit) {
                    if (MemoryUtil.memGetInt(scan + 4L) == 1 && MemoryUtil.memGetInt(scan + 16L) == 0) {
                        break;
                    }
                    chunk++;
                    scan += 20L;
                }
                if (chunk == 0) {
                    chunk = limit;
                }
            } else {
                chunk = limit;
            }
            int payloadBytes = chunk * 20;
            int pktBytes = 16 + align8(payloadBytes);
            int off = preparePacket(cb, cbAddr, pktBytes, hasDrawIndexed);
            if (off < 0) {
                return finishRemainingIndirectViaLwjgl(cb, pCommandsAddr, emitted, drawCount);
            }
            writeHeader(off, OP_DRAW_INDEXED_BATCH, pktBytes);
            streamSeg.set(ValueLayout.JAVA_INT, off + 8L, chunk);
            streamSeg.set(ValueLayout.JAVA_INT, off + 12L, 0);
            MemoryUtil.memCopy(pCommandsAddr + (emitted * 20L), streamBaseAddr + off + 16L, payloadBytes);
            if ((chunk & 1) != 0) {
                streamSeg.set(ValueLayout.JAVA_INT, off + 16L + payloadBytes, 0);
            }
            commitPacket(pktBytes);
            emitted += chunk;
        }
        return true;
    }

    private static boolean finishRemainingIndirectViaLwjgl(
            VkCommandBuffer cb,
            long pCommandsAddr,
            int emitted,
            int drawCount
    ) {
        if (emitted == 0 || cb == null) {
            return false;
        }
        long cur = pCommandsAddr + (emitted * 20L);
        for (int i = emitted; i < drawCount; i++) {
            VK12.vkCmdDrawIndexed(
                    cb,
                    MemoryUtil.memGetInt(cur),
                    MemoryUtil.memGetInt(cur + 4L),
                    MemoryUtil.memGetInt(cur + 8L),
                    MemoryUtil.memGetInt(cur + 12L),
                    MemoryUtil.memGetInt(cur + 16L));
            cur += 20L;
        }
        return true;
    }

    /**
     * Encodes {@code drawCount} indexed draws from an off-heap array of 12-byte
     * {@code VkMultiDrawIndexedInfoEXT} entries ({@code firstIndex, indexCount, vertexOffset})
     * with {@code instanceCount = 1} and {@code firstInstance = 0}. When {@code VK_EXT_multi_draw}
     * is available and {@link DirectTerrainDraws#isTerrainMultiDrawEnabled()} is {@code true},
     * emits {@link #OP_DRAW_MULTI_INDEXED_EXT} directly via a single copy per chunk (chunked at
     * {@link #MAX_MULTI_DRAWS}); otherwise falls back to {@link #OP_DRAW_INDEXED_BATCH}.
     */
    public boolean encodeDrawIndexedBatchFromMultiDraw(VkCommandBuffer cb, long pCommandsAddr, int drawCount) {
        return encodeDrawIndexedBatchFromMultiDrawRaw(
                cb, cb != null ? cb.address() : 0L, pCommandsAddr, drawCount);
    }

    public boolean encodeDrawIndexedBatchFromMultiDrawRaw(
            VkCommandBuffer cb,
            long cbAddr,
            long pCommandsAddr,
            int drawCount
    ) {
        return encodeDrawIndexedBatchFromMultiDrawRaw(
                cb, cbAddr, pCommandsAddr, drawCount, DirectTerrainDraws.isTerrainMultiDrawEnabled());
    }

    public boolean encodeDrawIndexedBatchFromMultiDrawRaw(
            VkCommandBuffer cb,
            long cbAddr,
            long pCommandsAddr,
            int drawCount,
            boolean preferMultiDrawExt
    ) {
        boolean useMultiDraw = preferMultiDrawExt && hasDrawMultiIndexedExt;
        if (drawCount == 0) {
            return isActive() && (useMultiDraw ? hasDrawMultiIndexedExt : hasDrawIndexed);
        }
        if (drawCount < 0 || pCommandsAddr == 0L || cbAddr == 0L
                || !(useMultiDraw ? hasDrawMultiIndexedExt : hasDrawIndexed) || !isActive()) {
            if (writeOffset > 0) {
                flush();
            }
            return false;
        }
        if (useMultiDraw) {
            int maxMultiPerPacket = Math.min(MAX_MULTI_DRAWS, (capacityBytes - 32) / 12);
            if (maxMultiPerPacket >= 1) {
                int emitted = 0;
                while (emitted < drawCount) {
                    int chunk = Math.min(drawCount - emitted, maxMultiPerPacket);
                    int payloadBytes = chunk * 12;
                    int pktBytes = 32 + align8(payloadBytes);
                    int off = preparePacket(cb, cbAddr, pktBytes, hasDrawMultiIndexedExt);
                    if (off < 0) {
                        return finishRemainingMultiDrawViaLwjgl(cb, pCommandsAddr, emitted, drawCount, true);
                    }
                    writeHeader(off, OP_DRAW_MULTI_INDEXED_EXT, pktBytes);
                    streamSeg.set(ValueLayout.JAVA_INT, off + 8L, chunk);
                    streamSeg.set(ValueLayout.JAVA_INT, off + 12L, 1);
                    streamSeg.set(ValueLayout.JAVA_INT, off + 16L, 0);
                    streamSeg.set(ValueLayout.JAVA_INT, off + 20L, 0);
                    streamSeg.set(ValueLayout.JAVA_INT, off + 24L, 0);
                    streamSeg.set(ValueLayout.JAVA_INT, off + 28L, 0);
                    MemoryUtil.memCopy(pCommandsAddr + (emitted * 12L), streamBaseAddr + off + 32L, payloadBytes);
                    if ((chunk & 1) != 0) {
                        streamSeg.set(ValueLayout.JAVA_INT, off + 32L + payloadBytes, 0);
                    }
                    commitPacket(pktBytes);
                    emitted += chunk;
                }
                return true;
            }
        }
        if (!hasDrawIndexed) {
            if (writeOffset > 0) {
                flush();
            }
            return false;
        }
        int maxPerPacket = Math.min(MAX_DRAW_INDEXED_BATCH, (capacityBytes - 16) / 20);
        if (maxPerPacket < 1) {
            if (writeOffset > 0) {
                flush();
            }
            return false;
        }
        int emitted = 0;
        while (emitted < drawCount) {
            int chunk = Math.min(drawCount - emitted, maxPerPacket);
            int payloadBytes = chunk * 20;
            int pktBytes = 16 + align8(payloadBytes);
            int off = preparePacket(cb, cbAddr, pktBytes, hasDrawIndexed);
            if (off < 0) {
                return finishRemainingMultiDrawViaLwjgl(cb, pCommandsAddr, emitted, drawCount, false);
            }
            writeHeader(off, OP_DRAW_INDEXED_BATCH, pktBytes);
            streamSeg.set(ValueLayout.JAVA_INT, off + 8L, chunk);
            streamSeg.set(ValueLayout.JAVA_INT, off + 12L, 0);
            long s = pCommandsAddr + (emitted * 12L);
            long d = streamBaseAddr + off + 16L;
            for (int i = 0; i < chunk; i++) {
                int firstIndex = MemoryUtil.memGetInt(s);
                int indexCount = MemoryUtil.memGetInt(s + 4L);
                int vertexOffset = MemoryUtil.memGetInt(s + 8L);
                MemoryUtil.memPutInt(d, indexCount);
                MemoryUtil.memPutInt(d + 4L, 1);
                MemoryUtil.memPutInt(d + 8L, firstIndex);
                MemoryUtil.memPutInt(d + 12L, vertexOffset);
                MemoryUtil.memPutInt(d + 16L, 0);
                s += 12L;
                d += 20L;
            }
            if ((chunk & 1) != 0) {
                streamSeg.set(ValueLayout.JAVA_INT, off + 16L + payloadBytes, 0);
            }
            commitPacket(pktBytes);
            emitted += chunk;
        }
        return true;
    }

    private static boolean finishRemainingMultiDrawViaLwjgl(
            VkCommandBuffer cb,
            long pCommandsAddr,
            int emitted,
            int drawCount,
            boolean preferMultiDrawExt
    ) {
        if (emitted == 0 || cb == null) {
            return false;
        }
        int remaining = drawCount - emitted;
        long base = pCommandsAddr + (emitted * 12L);
        VKCapabilitiesDevice caps = cb.getCapabilities();
        if (preferMultiDrawExt && caps != null && caps.vkCmdDrawMultiIndexedEXT != 0L) {
            EXTMultiDraw.nvkCmdDrawMultiIndexedEXT(cb, remaining, base, 1, 0, 12, 0L);
            return true;
        }
        long cur = base;
        for (int i = 0; i < remaining; i++) {
            int firstIndex = MemoryUtil.memGetInt(cur);
            int indexCount = MemoryUtil.memGetInt(cur + 4L);
            int vertexOffset = MemoryUtil.memGetInt(cur + 8L);
            VK12.vkCmdDrawIndexed(cb, indexCount, 1, firstIndex, vertexOffset, 0);
            cur += 12L;
        }
        return true;
    }

    // =========================================================================
    // Flush & safe atomic fallback replay
    // =========================================================================

    /**
     * Flushes all buffered commands to the active {@code VkCommandBuffer} in a single Panama FFM call.
     *
     * @return number of commands executed ({@code >= 0}), or {@code 0} if buffer was empty.
     */
    public int flush() {
        int byteLen = this.writeOffset;
        if (closed || byteLen == 0) {
            return 0;
        }
        int cmdCount = this.pendingCommands;
        long cbAddr = this.pendingCmdBufAddr;
        MemorySegment cbSeg = this.pendingCmdBufSeg;
        VkCommandBuffer vkCb = this.pendingVkCmdBuf;
        this.writeOffset = 0;
        this.pendingCommands = 0;
        this.pendingVkCmdBuf = null;

        int executed;
        if (nativeUsable) {
            boolean useCritical = useCriticalDowncall
                    && !VulkanFastPathConfig.isVulkanDebugCallbackActive()
                    && cmdCount <= CRITICAL_MAX_COMMANDS;
            try {
                executed = useCritical
                        ? NativeFfmBridge.executeVkCmdStream(cbSeg, dispatchSeg, streamSeg, byteLen)
                        : NativeFfmBridge.executeVkCmdStreamNonCritical(cbSeg, dispatchSeg, streamSeg, byteLen);
            } catch (Throwable t) {
                VulkanFastPathConfig.triggerRuntimeCmdStreamFallback("FFM exception: " + t.getMessage());
                return replayFallback(vkCb, cbAddr, byteLen);
            }
            if (executed < 0) {
                // Native Pass 1 is atomic: zero commands were issued on the VkCommandBuffer.
                VulkanFastPathConfig.triggerRuntimeCmdStreamFallback("native validation rc=" + executed);
                return replayFallback(vkCb, cbAddr, byteLen);
            }
            if (VulkanFastPathConfig.statsEnabled) {
                VulkanFastPathConfig.STAT_CMD_STREAM_FLUSHES.incrementAndGet();
                VulkanFastPathConfig.STAT_CMD_STREAM_COMMANDS.addAndGet(executed);
            }
            return executed;
        }
        return replayFallback(vkCb, cbAddr, byteLen);
    }

    private int replayFallback(VkCommandBuffer vkCb, long cbAddr, int byteLen) {
        if (fallbackReplay != null) {
            return fallbackReplay.replay(cbAddr, streamSeg, byteLen);
        }
        if (vkCb != null) {
            return replayStreamViaLwjgl(vkCb, streamSeg, byteLen);
        }
        throw new IllegalStateException(
                "Native command stream fallback replay had no VkCommandBuffer or FallbackReplay sink (byteLen="
                        + byteLen + ")");
    }

    /**
     * Pass-1 atomic validator matching {@code vk_cmd_stream.c} so fallback LWJGL replay never
     * partially executes or silently drops packets on malformed input.
     *
     * @return validated command count ({@code >= 0})
     * @throws IllegalStateException if any packet is malformed or out of bounds
     */
    public static int validateStream(MemorySegment stream, int byteLen) {
        if (byteLen == 0) {
            return 0;
        }
        if (stream == null || byteLen < 0 || (byteLen & 7) != 0 || byteLen > MAX_STREAM_CAPACITY_BYTES) {
            throw new IllegalStateException("Malformed command stream header/length: byteLen=" + byteLen);
        }
        int off = 0;
        int cmdCount = 0;
        while (off < byteLen) {
            if (byteLen - off < 8) {
                throw new IllegalStateException("Truncated command packet header at offset " + off);
            }
            short op = stream.get(ValueLayout.JAVA_SHORT, off);
            short aux = stream.get(ValueLayout.JAVA_SHORT, off + 2L);
            int pktBytes = stream.get(ValueLayout.JAVA_INT, off + 4L);
            if (aux != 0 || pktBytes < 8 || (pktBytes & 7) != 0 || pktBytes > (byteLen - off)) {
                throw new IllegalStateException("Invalid packet header op=" + op + " aux=" + aux
                        + " pktBytes=" + pktBytes + " at offset " + off);
            }
            int expected;
            switch (op) {
                case OP_BIND_PIPELINE -> expected = 24;
                case OP_BIND_DESCRIPTOR_SETS -> {
                    if (pktBytes < 32) {
                        throw new IllegalStateException("Short OP_BIND_DESCRIPTOR_SETS packet");
                    }
                    int setCount = stream.get(ValueLayout.JAVA_INT, off + 16L);
                    int dynCount = stream.get(ValueLayout.JAVA_INT, off + 20L);
                    if (setCount < 1 || setCount > MAX_DESCRIPTOR_SETS || dynCount < 0 || dynCount > MAX_DYNAMIC_OFFSETS) {
                        throw new IllegalStateException("Invalid OP_BIND_DESCRIPTOR_SETS counts: "
                                + setCount + "/" + dynCount);
                    }
                    expected = 32 + (setCount * 8) + align8(dynCount * 4);
                }
                case OP_PUSH_CONSTANTS -> {
                    if (pktBytes < 32) {
                        throw new IllegalStateException("Short OP_PUSH_CONSTANTS packet");
                    }
                    int pcOff = stream.get(ValueLayout.JAVA_INT, off + 12L);
                    int size = stream.get(ValueLayout.JAVA_INT, off + 16L);
                    int reserved = stream.get(ValueLayout.JAVA_INT, off + 20L);
                    if (reserved != 0 || pcOff < 0 || (pcOff & 3) != 0 || size < 4 || (size & 3) != 0
                            || size > MAX_PUSH_CONSTANTS_BYTES || ((long) pcOff + (long) size) > 0xFFFFFFFFL) {
                        throw new IllegalStateException("Invalid OP_PUSH_CONSTANTS range off=" + pcOff + " size=" + size);
                    }
                    expected = 32 + align8(size);
                }
                case OP_BIND_VERTEX_BUFFERS -> {
                    if (pktBytes < 16) {
                        throw new IllegalStateException("Short OP_BIND_VERTEX_BUFFERS packet");
                    }
                    int count = stream.get(ValueLayout.JAVA_INT, off + 12L);
                    if (count < 1 || count > MAX_VERTEX_BINDINGS) {
                        throw new IllegalStateException("Invalid OP_BIND_VERTEX_BUFFERS count=" + count);
                    }
                    expected = 16 + (count * 16);
                }
                case OP_BIND_INDEX_BUFFER -> expected = 32;
                case OP_SET_VIEWPORT -> {
                    if (pktBytes < 16) {
                        throw new IllegalStateException("Short OP_SET_VIEWPORT packet");
                    }
                    int count = stream.get(ValueLayout.JAVA_INT, off + 12L);
                    if (count < 1 || count > MAX_VIEWPORTS) {
                        throw new IllegalStateException("Invalid OP_SET_VIEWPORT count=" + count);
                    }
                    expected = 16 + (count * 24);
                }
                case OP_SET_SCISSOR -> {
                    if (pktBytes < 16) {
                        throw new IllegalStateException("Short OP_SET_SCISSOR packet");
                    }
                    int count = stream.get(ValueLayout.JAVA_INT, off + 12L);
                    if (count < 1 || count > MAX_SCISSORS) {
                        throw new IllegalStateException("Invalid OP_SET_SCISSOR count=" + count);
                    }
                    expected = 16 + (count * 16);
                }
                case OP_DRAW -> expected = 24;
                case OP_DRAW_INDEXED, OP_DRAW_INDIRECT, OP_DRAW_INDEXED_INDIRECT -> expected = 32;
                case OP_DRAW_INDEXED_INDIRECT_COUNT -> expected = 48;
                case OP_PUSH_DESCRIPTOR_SET -> {
                    if (pktBytes < 32) {
                        throw new IllegalStateException("Short OP_PUSH_DESCRIPTOR_SET packet");
                    }
                    int writeCount = stream.get(ValueLayout.JAVA_INT, off + 16L);
                    int reserved = stream.get(ValueLayout.JAVA_INT, off + 20L);
                    if (reserved != 0 || writeCount < 1 || writeCount > MAX_PUSH_DESCRIPTORS) {
                        throw new IllegalStateException("Invalid OP_PUSH_DESCRIPTOR_SET writeCount=" + writeCount);
                    }
                    expected = 32 + (writeCount * 32);
                    if (pktBytes != expected) {
                        throw new IllegalStateException("Packet length mismatch for OP_PUSH_DESCRIPTOR_SET");
                    }
                    for (int i = 0; i < writeCount; i++) {
                        long entryOff = off + 32L + (i * 32L);
                        int descType = stream.get(ValueLayout.JAVA_INT, entryOff + 4L);
                        if (isBufferDescriptorType(descType) || isImageDescriptorType(descType)) {
                            continue;
                        }
                        if (isTexelBufferDescriptorType(descType)) {
                            long view = stream.get(ValueLayout.JAVA_LONG, entryOff + 8L);
                            long h1 = stream.get(ValueLayout.JAVA_LONG, entryOff + 16L);
                            long extra = stream.get(ValueLayout.JAVA_LONG, entryOff + 24L);
                            if (view == 0L || h1 != 0L || extra != 0L) {
                                throw new IllegalStateException(
                                        "Invalid OP_PUSH_DESCRIPTOR_SET texel entry view=" + view
                                                + " h1=" + h1 + " extra=" + extra);
                            }
                            continue;
                        }
                        throw new IllegalStateException("Unsupported OP_PUSH_DESCRIPTOR_SET type=" + descType);
                    }
                }
                case OP_DRAW_MULTI_EXT -> {
                    if (pktBytes < 24) {
                        throw new IllegalStateException("Short OP_DRAW_MULTI_EXT packet");
                    }
                    int drawCount = stream.get(ValueLayout.JAVA_INT, off + 8L);
                    int reserved = stream.get(ValueLayout.JAVA_INT, off + 20L);
                    if (reserved != 0 || drawCount < 1 || drawCount > MAX_MULTI_DRAWS) {
                        throw new IllegalStateException("Invalid OP_DRAW_MULTI_EXT drawCount=" + drawCount);
                    }
                    expected = 24 + (drawCount * 8);
                }
                case OP_DRAW_MULTI_INDEXED_EXT -> {
                    if (pktBytes < 32) {
                        throw new IllegalStateException("Short OP_DRAW_MULTI_INDEXED_EXT packet");
                    }
                    int drawCount = stream.get(ValueLayout.JAVA_INT, off + 8L);
                    int hasVertexOffset = stream.get(ValueLayout.JAVA_INT, off + 20L);
                    int vertexOffset = stream.get(ValueLayout.JAVA_INT, off + 24L);
                    int reserved = stream.get(ValueLayout.JAVA_INT, off + 28L);
                    if (reserved != 0 || drawCount < 1 || drawCount > MAX_MULTI_DRAWS
                            || (hasVertexOffset != 0 && hasVertexOffset != 1)
                            || (hasVertexOffset == 0 && vertexOffset != 0)) {
                        throw new IllegalStateException("Invalid OP_DRAW_MULTI_INDEXED_EXT header");
                    }
                    expected = 32 + align8(drawCount * 12);
                }
                case OP_DRAW_INDEXED_BATCH -> {
                    if (pktBytes < 16) {
                        throw new IllegalStateException("Short OP_DRAW_INDEXED_BATCH packet");
                    }
                    int drawCount = stream.get(ValueLayout.JAVA_INT, off + 8L);
                    int reserved = stream.get(ValueLayout.JAVA_INT, off + 12L);
                    if (reserved != 0 || drawCount < 1 || drawCount > MAX_DRAW_INDEXED_BATCH) {
                        throw new IllegalStateException("Invalid OP_DRAW_INDEXED_BATCH drawCount=" + drawCount);
                    }
                    expected = 16 + align8(drawCount * 20);
                }
                default -> throw new IllegalStateException("Unknown command stream opcode: " + op);
            }
            if (pktBytes != expected) {
                throw new IllegalStateException("Packet length mismatch for op=" + op
                        + ": got=" + pktBytes + " expected=" + expected);
            }
            off += pktBytes;
            cmdCount++;
        }
        return cmdCount;
    }

    /**
     * Pure-LWJGL fallback decoder for atomic recovery if native FFM validation ever fails.
     * Validates the entire stream before issuing any Vulkan call and throws on malformed input
     * instead of silently dropping draws.
     */
    public static int replayStreamViaLwjgl(VkCommandBuffer cb, MemorySegment stream, int byteLen) {
        if (byteLen == 0) {
            return 0;
        }
        if (cb == null) {
            throw new IllegalArgumentException("VkCommandBuffer must not be null for fallback replay");
        }
        int expectedCount = validateStream(stream, byteLen);
        int off = 0;
        int executed = 0;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            while (off < byteLen) {
                short op = stream.get(ValueLayout.JAVA_SHORT, off);
                int pktBytes = stream.get(ValueLayout.JAVA_INT, off + 4L);
                switch (op) {
                    case OP_BIND_PIPELINE -> {
                        int bindPoint = stream.get(ValueLayout.JAVA_INT, off + 8L);
                        long pipeline = stream.get(ValueLayout.JAVA_LONG, off + 16L);
                        VK12.vkCmdBindPipeline(cb, bindPoint, pipeline);
                    }
                    case OP_BIND_DESCRIPTOR_SETS -> {
                        int bindPoint = stream.get(ValueLayout.JAVA_INT, off + 8L);
                        int firstSet = stream.get(ValueLayout.JAVA_INT, off + 12L);
                        int setCount = stream.get(ValueLayout.JAVA_INT, off + 16L);
                        int dynCount = stream.get(ValueLayout.JAVA_INT, off + 20L);
                        long layout = stream.get(ValueLayout.JAVA_LONG, off + 24L);
                        try (MemoryStack frame = stack.push()) {
                            LongBuffer sets = frame.mallocLong(setCount);
                            for (int i = 0; i < setCount; i++) {
                                sets.put(i, stream.get(ValueLayout.JAVA_LONG, off + 32L + (i * 8L)));
                            }
                            IntBuffer dyns = null;
                            if (dynCount > 0) {
                                dyns = frame.mallocInt(dynCount);
                                long dynBase = off + 32L + (setCount * 8L);
                                for (int i = 0; i < dynCount; i++) {
                                    dyns.put(i, stream.get(ValueLayout.JAVA_INT, dynBase + (i * 4L)));
                                }
                            }
                            VK12.vkCmdBindDescriptorSets(cb, bindPoint, layout, firstSet, sets, dyns);
                        }
                    }
                    case OP_PUSH_CONSTANTS -> {
                        int stages = stream.get(ValueLayout.JAVA_INT, off + 8L);
                        int pcOff = stream.get(ValueLayout.JAVA_INT, off + 12L);
                        int size = stream.get(ValueLayout.JAVA_INT, off + 16L);
                        long layout = stream.get(ValueLayout.JAVA_LONG, off + 24L);
                        try (MemoryStack frame = stack.push()) {
                            ByteBuffer data = frame.malloc(size);
                            MemoryUtil.memCopy(stream.address() + off + 32L, MemoryUtil.memAddress(data), size);
                            VK12.vkCmdPushConstants(cb, layout, stages, pcOff, data);
                        }
                    }
                    case OP_BIND_VERTEX_BUFFERS -> {
                        int firstBinding = stream.get(ValueLayout.JAVA_INT, off + 8L);
                        int count = stream.get(ValueLayout.JAVA_INT, off + 12L);
                        try (MemoryStack frame = stack.push()) {
                            LongBuffer bufs = frame.mallocLong(count);
                            LongBuffer offs = frame.mallocLong(count);
                            long offBase = off + 16L + (count * 8L);
                            for (int i = 0; i < count; i++) {
                                bufs.put(i, stream.get(ValueLayout.JAVA_LONG, off + 16L + (i * 8L)));
                                offs.put(i, stream.get(ValueLayout.JAVA_LONG, offBase + (i * 8L)));
                            }
                            VK12.vkCmdBindVertexBuffers(cb, firstBinding, bufs, offs);
                        }
                    }
                    case OP_BIND_INDEX_BUFFER -> {
                        int indexType = stream.get(ValueLayout.JAVA_INT, off + 8L);
                        long buffer = stream.get(ValueLayout.JAVA_LONG, off + 16L);
                        long offset = stream.get(ValueLayout.JAVA_LONG, off + 24L);
                        VK12.vkCmdBindIndexBuffer(cb, buffer, offset, indexType);
                    }
                    case OP_SET_VIEWPORT -> {
                        int firstVp = stream.get(ValueLayout.JAVA_INT, off + 8L);
                        int count = stream.get(ValueLayout.JAVA_INT, off + 12L);
                        try (MemoryStack frame = stack.push()) {
                            VkViewport.Buffer vps = VkViewport.malloc(count, frame);
                            MemoryUtil.memCopy(stream.address() + off + 16L, vps.address(), count * 24L);
                            VK12.vkCmdSetViewport(cb, firstVp, vps);
                        }
                    }
                    case OP_SET_SCISSOR -> {
                        int firstSc = stream.get(ValueLayout.JAVA_INT, off + 8L);
                        int count = stream.get(ValueLayout.JAVA_INT, off + 12L);
                        try (MemoryStack frame = stack.push()) {
                            VkRect2D.Buffer scs = VkRect2D.malloc(count, frame);
                            MemoryUtil.memCopy(stream.address() + off + 16L, scs.address(), count * 16L);
                            VK12.vkCmdSetScissor(cb, firstSc, scs);
                        }
                    }
                    case OP_DRAW -> VK12.vkCmdDraw(
                            cb,
                            stream.get(ValueLayout.JAVA_INT, off + 8L),
                            stream.get(ValueLayout.JAVA_INT, off + 12L),
                            stream.get(ValueLayout.JAVA_INT, off + 16L),
                            stream.get(ValueLayout.JAVA_INT, off + 20L));
                    case OP_DRAW_INDEXED -> VK12.vkCmdDrawIndexed(
                            cb,
                            stream.get(ValueLayout.JAVA_INT, off + 8L),
                            stream.get(ValueLayout.JAVA_INT, off + 12L),
                            stream.get(ValueLayout.JAVA_INT, off + 16L),
                            stream.get(ValueLayout.JAVA_INT, off + 20L),
                            stream.get(ValueLayout.JAVA_INT, off + 24L));
                    case OP_DRAW_INDIRECT -> VK12.vkCmdDrawIndirect(
                            cb,
                            stream.get(ValueLayout.JAVA_LONG, off + 16L),
                            stream.get(ValueLayout.JAVA_LONG, off + 24L),
                            stream.get(ValueLayout.JAVA_INT, off + 8L),
                            stream.get(ValueLayout.JAVA_INT, off + 12L));
                    case OP_DRAW_INDEXED_INDIRECT -> VK12.vkCmdDrawIndexedIndirect(
                            cb,
                            stream.get(ValueLayout.JAVA_LONG, off + 16L),
                            stream.get(ValueLayout.JAVA_LONG, off + 24L),
                            stream.get(ValueLayout.JAVA_INT, off + 8L),
                            stream.get(ValueLayout.JAVA_INT, off + 12L));
                    case OP_DRAW_INDEXED_INDIRECT_COUNT -> {
                        int maxCount = stream.get(ValueLayout.JAVA_INT, off + 8L);
                        int stride = stream.get(ValueLayout.JAVA_INT, off + 12L);
                        long buf = stream.get(ValueLayout.JAVA_LONG, off + 16L);
                        long bufOff = stream.get(ValueLayout.JAVA_LONG, off + 24L);
                        long cntBuf = stream.get(ValueLayout.JAVA_LONG, off + 32L);
                        long cntOff = stream.get(ValueLayout.JAVA_LONG, off + 40L);
                        if (VulkanCoreDispatch.hasDrawIndirectCount(cb)) {
                            VulkanCoreDispatch.cmdDrawIndexedIndirectCount(
                                    cb, buf, bufOff, cntBuf, cntOff, maxCount, stride);
                        }
                    }
                    case OP_PUSH_DESCRIPTOR_SET -> {
                        int bindPoint = stream.get(ValueLayout.JAVA_INT, off + 8L);
                        int set = stream.get(ValueLayout.JAVA_INT, off + 12L);
                        int writeCount = stream.get(ValueLayout.JAVA_INT, off + 16L);
                        long layout = stream.get(ValueLayout.JAVA_LONG, off + 24L);
                        if (VulkanCoreDispatch.hasPushDescriptorSet(cb)) {
                            try (MemoryStack frame = stack.push()) {
                                VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(writeCount, frame);
                                for (int i = 0; i < writeCount; i++) {
                                    long base = off + 32L + (i * 32L);
                                    int dstBinding = stream.get(ValueLayout.JAVA_INT, base);
                                    int descType = stream.get(ValueLayout.JAVA_INT, base + 4L);
                                    long h0 = stream.get(ValueLayout.JAVA_LONG, base + 8L);
                                    long h1 = stream.get(ValueLayout.JAVA_LONG, base + 16L);
                                    long extra = stream.get(ValueLayout.JAVA_LONG, base + 24L);

                                    VkWriteDescriptorSet w = writes.get(i);
                                    w.sType$Default();
                                    w.dstBinding(dstBinding);
                                    w.dstArrayElement(0);
                                    w.descriptorCount(1);
                                    w.descriptorType(descType);
                                    if (isBufferDescriptorType(descType)) {
                                        VkDescriptorBufferInfo.Buffer bi = VkDescriptorBufferInfo.calloc(1, frame);
                                        bi.buffer(h0).offset(h1).range(extra);
                                        w.pBufferInfo(bi);
                                    } else if (isImageDescriptorType(descType)) {
                                        VkDescriptorImageInfo.Buffer ii = VkDescriptorImageInfo.calloc(1, frame);
                                        ii.sampler(h0).imageView(h1).imageLayout((int) extra);
                                        w.pImageInfo(ii);
                                    } else {
                                        w.pTexelBufferView(frame.longs(h0));
                                    }
                                }
                                VulkanCoreDispatch.cmdPushDescriptorSet(cb, bindPoint, layout, set, writes);
                            }
                        }
                    }
                    case OP_DRAW_MULTI_EXT -> {
                        int drawCount = stream.get(ValueLayout.JAVA_INT, off + 8L);
                        int instanceCount = stream.get(ValueLayout.JAVA_INT, off + 12L);
                        int firstInstance = stream.get(ValueLayout.JAVA_INT, off + 16L);
                        EXTMultiDraw.nvkCmdDrawMultiEXT(
                                cb, drawCount, stream.address() + off + 24L, instanceCount, firstInstance, 8);
                    }
                    case OP_DRAW_MULTI_INDEXED_EXT -> {
                        int drawCount = stream.get(ValueLayout.JAVA_INT, off + 8L);
                        int instanceCount = stream.get(ValueLayout.JAVA_INT, off + 12L);
                        int firstInstance = stream.get(ValueLayout.JAVA_INT, off + 16L);
                        int hasVertexOffset = stream.get(ValueLayout.JAVA_INT, off + 20L);
                        long pVertexOffset = hasVertexOffset != 0 ? (stream.address() + off + 24L) : 0L;
                        EXTMultiDraw.nvkCmdDrawMultiIndexedEXT(
                                cb, drawCount, stream.address() + off + 32L,
                                instanceCount, firstInstance, 12, pVertexOffset);
                    }
                    case OP_DRAW_INDEXED_BATCH -> {
                        int drawCount = stream.get(ValueLayout.JAVA_INT, off + 8L);
                        long cur = stream.address() + off + 16L;
                        for (int i = 0; i < drawCount; i++) {
                            VK12.vkCmdDrawIndexed(
                                    cb,
                                    MemoryUtil.memGetInt(cur),
                                    MemoryUtil.memGetInt(cur + 4L),
                                    MemoryUtil.memGetInt(cur + 8L),
                                    MemoryUtil.memGetInt(cur + 12L),
                                    MemoryUtil.memGetInt(cur + 16L));
                            cur += 20L;
                        }
                    }
                    default -> throw new IllegalStateException("Unexpected opcode after validation: " + op);
                }
                off += pktBytes;
                executed++;
            }
        }
        if (executed != expectedCount) {
            throw new IllegalStateException("Replay command count mismatch: " + executed + " != " + expectedCount);
        }
        return executed;
    }

    /**
     * Discards any unflushed packets without touching Vulkan and releases the off-heap Arena.
     */
    @Override
    public void close() {
        if (!closed) {
            closed = true;
            writeOffset = 0;
            pendingCommands = 0;
            pendingCmdBufAddr = 0L;
            pendingCmdBufSeg = MemorySegment.NULL;
            pendingVkCmdBuf = null;
            arena.close();
        }
    }
}
