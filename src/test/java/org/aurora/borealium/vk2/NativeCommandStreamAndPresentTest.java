package org.aurora.borealium.vk2;

import com.mojang.renderpearl.api.device.GpuSurface;
import org.aurora.borealium.ffm.NativeFfmBridge;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.KHRSurface;
import org.lwjgl.vulkan.KHRSwapchain;
import org.lwjgl.vulkan.VK10;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive verification for:
 * <ol>
 *   <li>Part A: Native C + Panama FFM off-heap Vulkan command-stream encoder/decoder
 *       (all 12 opcodes, ARM64 alignment/bounds/atomic rejection, auto-flush on overflow/CB switch/
 *       disable/unstreamed commands, fallback replay, and sgvulkanite deferral).</li>
 *   <li>Part B: Uncapped Wayland swapchain present policy ({@code IMMEDIATE}/{@code MAILBOX},
 *       {@code minImageCount >= 4} clamping) and thread-safe {@link AsyncPresentQueue} +
 *       {@link VulkanQueueSync} concurrency stress test (1,500+ submits with zero concurrent
 *       {@code VkQueue} access and zero stale swapchain UAF).</li>
 * </ol>
 */
class NativeCommandStreamAndPresentTest {

    @BeforeEach
    void resetState() {
        VulkanFastPathConfig.resetDefaults();
        VulkanFastPathConfig.resetStats();
        VulkanFastPathConfig.statsEnabled = true;
        TexelBufferViewCache.setSgvulkaniteLoadedForTest(false);
    }

    @AfterEach
    void cleanupState() {
        TexelBufferViewCache.setSgvulkaniteLoadedForTest(false);
        VulkanFastPathConfig.resetDefaults();
        VulkanFastPathConfig.resetStats();
    }

    // =========================================================================
    // Mock Vulkan C-ABI dispatch recorder using Panama Linker.upcallStub
    // =========================================================================

    static final class MockVkRecorder implements AutoCloseable {
        final Arena stubArena = Arena.ofConfined();
        final List<String> log = new ArrayList<>();

        final long pfnBindPipeline;
        final long pfnBindDescriptorSets;
        final long pfnPushConstants;
        final long pfnBindVertexBuffers;
        final long pfnBindIndexBuffer;
        final long pfnSetViewport;
        final long pfnSetScissor;
        final long pfnDraw;
        final long pfnDrawIndexed;
        final long pfnDrawIndirect;
        final long pfnDrawIndexedIndirect;
        final long pfnDrawIndexedIndirectCount;
        final long pfnPushDescriptorSet;
        final long pfnDrawMultiEXT;
        final long pfnDrawMultiIndexedEXT;

        MockVkRecorder() throws Throwable {
            Linker linker = Linker.nativeLinker();
            MethodHandles.Lookup lookup = MethodHandles.lookup();

            this.pfnBindPipeline = upcall(linker, lookup, "vkCmdBindPipeline",
                    MethodType.methodType(void.class, MemorySegment.class, int.class, long.class),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG));

            this.pfnBindDescriptorSets = upcall(linker, lookup, "vkCmdBindDescriptorSets",
                    MethodType.methodType(void.class, MemorySegment.class, int.class, long.class, int.class,
                            int.class, MemorySegment.class, int.class, MemorySegment.class),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                            ValueLayout.JAVA_INT, ValueLayout.ADDRESS));

            this.pfnPushConstants = upcall(linker, lookup, "vkCmdPushConstants",
                    MethodType.methodType(void.class, MemorySegment.class, long.class, int.class, int.class,
                            int.class, MemorySegment.class),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS));

            this.pfnBindVertexBuffers = upcall(linker, lookup, "vkCmdBindVertexBuffers",
                    MethodType.methodType(void.class, MemorySegment.class, int.class, int.class,
                            MemorySegment.class, MemorySegment.class),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                            ValueLayout.ADDRESS, ValueLayout.ADDRESS));

            this.pfnBindIndexBuffer = upcall(linker, lookup, "vkCmdBindIndexBuffer",
                    MethodType.methodType(void.class, MemorySegment.class, long.class, long.class, int.class),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG,
                            ValueLayout.JAVA_INT));

            this.pfnSetViewport = upcall(linker, lookup, "vkCmdSetViewport",
                    MethodType.methodType(void.class, MemorySegment.class, int.class, int.class, MemorySegment.class),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                            ValueLayout.ADDRESS));

            this.pfnSetScissor = upcall(linker, lookup, "vkCmdSetScissor",
                    MethodType.methodType(void.class, MemorySegment.class, int.class, int.class, MemorySegment.class),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                            ValueLayout.ADDRESS));

            this.pfnDraw = upcall(linker, lookup, "vkCmdDraw",
                    MethodType.methodType(void.class, MemorySegment.class, int.class, int.class, int.class, int.class),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));

            this.pfnDrawIndexed = upcall(linker, lookup, "vkCmdDrawIndexed",
                    MethodType.methodType(void.class, MemorySegment.class, int.class, int.class, int.class,
                            int.class, int.class),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));

            this.pfnDrawIndirect = upcall(linker, lookup, "vkCmdDrawIndirect",
                    MethodType.methodType(void.class, MemorySegment.class, long.class, long.class, int.class, int.class),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));

            this.pfnDrawIndexedIndirect = upcall(linker, lookup, "vkCmdDrawIndexedIndirect",
                    MethodType.methodType(void.class, MemorySegment.class, long.class, long.class, int.class, int.class),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));

            this.pfnDrawIndexedIndirectCount = upcall(linker, lookup, "vkCmdDrawIndexedIndirectCount",
                    MethodType.methodType(void.class, MemorySegment.class, long.class, long.class, long.class,
                            long.class, int.class, int.class),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG,
                            ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));

            this.pfnPushDescriptorSet = upcall(linker, lookup, "vkCmdPushDescriptorSet",
                    MethodType.methodType(void.class, MemorySegment.class, int.class, long.class, int.class,
                            int.class, MemorySegment.class),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS));

            this.pfnDrawMultiEXT = upcall(linker, lookup, "vkCmdDrawMultiEXT",
                    MethodType.methodType(void.class, MemorySegment.class, int.class, MemorySegment.class,
                            int.class, int.class, int.class),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));

            this.pfnDrawMultiIndexedEXT = upcall(linker, lookup, "vkCmdDrawMultiIndexedEXT",
                    MethodType.methodType(void.class, MemorySegment.class, int.class, MemorySegment.class,
                            int.class, int.class, int.class, MemorySegment.class),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
        }

        private long upcall(
                Linker linker,
                MethodHandles.Lookup lookup,
                String name,
                MethodType type,
                FunctionDescriptor desc
        ) throws Throwable {
            MethodHandle mh = lookup.findVirtual(MockVkRecorder.class, name, type).bindTo(this);
            return linker.upcallStub(mh, desc, stubArena).address();
        }

        NativeCommandStreamEncoder createEncoder(int capacityBytes) {
            return NativeCommandStreamEncoder.createForTest(
                    capacityBytes,
                    false, // upcallStub requires normal downcall (not critical)
                    true,
                    null,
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
                    pfnDrawMultiEXT,
                    pfnDrawMultiIndexedEXT
            );
        }

        void vkCmdBindPipeline(MemorySegment cb, int bindPoint, long pipeline) {
            log.add("BIND_PIPELINE:cb=" + Long.toHexString(cb.address())
                    + ",bp=" + bindPoint + ",pipe=" + Long.toHexString(pipeline));
        }

        void vkCmdBindDescriptorSets(
                MemorySegment cb,
                int bindPoint,
                long layout,
                int firstSet,
                int setCount,
                MemorySegment pSets,
                int dynCount,
                MemorySegment pDyns
        ) {
            MemorySegment sets = pSets.reinterpret(setCount * 8L);
            StringBuilder sb = new StringBuilder();
            sb.append("BIND_DS:cb=").append(Long.toHexString(cb.address()))
                    .append(",bp=").append(bindPoint)
                    .append(",layout=").append(Long.toHexString(layout))
                    .append(",first=").append(firstSet)
                    .append(",sets=[");
            for (int i = 0; i < setCount; i++) {
                if (i > 0) sb.append(',');
                sb.append(Long.toHexString(sets.get(ValueLayout.JAVA_LONG, i * 8L)));
            }
            sb.append("],dyns=[");
            if (dynCount > 0) {
                MemorySegment dyns = pDyns.reinterpret(dynCount * 4L);
                for (int i = 0; i < dynCount; i++) {
                    if (i > 0) sb.append(',');
                    sb.append(dyns.get(ValueLayout.JAVA_INT, i * 4L));
                }
            } else {
                assertEquals(0L, pDyns.address(), "pDynamicOffsets must be NULL when dynCount == 0");
            }
            sb.append(']');
            log.add(sb.toString());
        }

        void vkCmdPushConstants(
                MemorySegment cb,
                long layout,
                int stages,
                int offset,
                int size,
                MemorySegment pValues
        ) {
            MemorySegment data = pValues.reinterpret(size);
            StringBuilder sb = new StringBuilder();
            sb.append("PUSH_CONST:cb=").append(Long.toHexString(cb.address()))
                    .append(",layout=").append(Long.toHexString(layout))
                    .append(",stages=").append(stages)
                    .append(",off=").append(offset)
                    .append(",size=").append(size)
                    .append(",ints=[");
            for (int i = 0; i < size; i += 4) {
                if (i > 0) sb.append(',');
                sb.append(data.get(ValueLayout.JAVA_INT_UNALIGNED, i));
            }
            sb.append(']');
            log.add(sb.toString());
        }

        void vkCmdBindVertexBuffers(
                MemorySegment cb,
                int firstBinding,
                int bindingCount,
                MemorySegment pBuffers,
                MemorySegment pOffsets
        ) {
            MemorySegment bufs = pBuffers.reinterpret(bindingCount * 8L);
            MemorySegment offs = pOffsets.reinterpret(bindingCount * 8L);
            StringBuilder sb = new StringBuilder();
            sb.append("BIND_VB:cb=").append(Long.toHexString(cb.address()))
                    .append(",first=").append(firstBinding)
                    .append(",bufs=[");
            for (int i = 0; i < bindingCount; i++) {
                if (i > 0) sb.append(',');
                sb.append(Long.toHexString(bufs.get(ValueLayout.JAVA_LONG, i * 8L)))
                        .append('@')
                        .append(offs.get(ValueLayout.JAVA_LONG, i * 8L));
            }
            sb.append(']');
            log.add(sb.toString());
        }

        void vkCmdBindIndexBuffer(MemorySegment cb, long buffer, long offset, int indexType) {
            log.add("BIND_IB:cb=" + Long.toHexString(cb.address())
                    + ",buf=" + Long.toHexString(buffer)
                    + ",off=" + offset + ",type=" + indexType);
        }

        void vkCmdSetViewport(MemorySegment cb, int firstVp, int count, MemorySegment pViewports) {
            MemorySegment vps = pViewports.reinterpret(count * 24L);
            float x = vps.get(ValueLayout.JAVA_FLOAT, 0L);
            float y = vps.get(ValueLayout.JAVA_FLOAT, 4L);
            float w = vps.get(ValueLayout.JAVA_FLOAT, 8L);
            float h = vps.get(ValueLayout.JAVA_FLOAT, 12L);
            float minD = vps.get(ValueLayout.JAVA_FLOAT, 16L);
            float maxD = vps.get(ValueLayout.JAVA_FLOAT, 20L);
            log.add("SET_VP:cb=" + Long.toHexString(cb.address())
                    + ",first=" + firstVp + ",cnt=" + count
                    + ",vp=" + x + "," + y + "," + w + "," + h + "," + minD + "," + maxD);
        }

        void vkCmdSetScissor(MemorySegment cb, int firstSc, int count, MemorySegment pScissors) {
            MemorySegment scs = pScissors.reinterpret(count * 16L);
            int x = scs.get(ValueLayout.JAVA_INT, 0L);
            int y = scs.get(ValueLayout.JAVA_INT, 4L);
            int w = scs.get(ValueLayout.JAVA_INT, 8L);
            int h = scs.get(ValueLayout.JAVA_INT, 12L);
            log.add("SET_SCISSOR:cb=" + Long.toHexString(cb.address())
                    + ",first=" + firstSc + ",cnt=" + count
                    + ",rect=" + x + "," + y + "," + w + "," + h);
        }

        void vkCmdDraw(MemorySegment cb, int vtxCnt, int instCnt, int firstVtx, int firstInst) {
            log.add("DRAW:cb=" + Long.toHexString(cb.address())
                    + "," + vtxCnt + "," + instCnt + "," + firstVtx + "," + firstInst);
        }

        void vkCmdDrawIndexed(
                MemorySegment cb,
                int idxCnt,
                int instCnt,
                int firstIdx,
                int vtxOff,
                int firstInst
        ) {
            log.add("DRAW_IDX:cb=" + Long.toHexString(cb.address())
                    + "," + idxCnt + "," + instCnt + "," + firstIdx + "," + vtxOff + "," + firstInst);
        }

        void vkCmdDrawIndirect(MemorySegment cb, long buf, long off, int drawCnt, int stride) {
            log.add("DRAW_IND:cb=" + Long.toHexString(cb.address())
                    + ",buf=" + Long.toHexString(buf) + ",off=" + off + ",cnt=" + drawCnt + ",stride=" + stride);
        }

        void vkCmdDrawIndexedIndirect(MemorySegment cb, long buf, long off, int drawCnt, int stride) {
            log.add("DRAW_IDX_IND:cb=" + Long.toHexString(cb.address())
                    + ",buf=" + Long.toHexString(buf) + ",off=" + off + ",cnt=" + drawCnt + ",stride=" + stride);
        }

        void vkCmdDrawIndexedIndirectCount(
                MemorySegment cb,
                long buf,
                long off,
                long cntBuf,
                long cntOff,
                int maxDrawCnt,
                int stride
        ) {
            log.add("DRAW_IDX_IND_CNT:cb=" + Long.toHexString(cb.address())
                    + ",buf=" + Long.toHexString(buf) + ",off=" + off
                    + ",cntBuf=" + Long.toHexString(cntBuf) + ",cntOff=" + cntOff
                    + ",max=" + maxDrawCnt + ",stride=" + stride);
        }

        void vkCmdPushDescriptorSet(
                MemorySegment cb,
                int bindPoint,
                long layout,
                int set,
                int writeCount,
                MemorySegment pWrites
        ) {
            MemorySegment writes = pWrites.reinterpret(writeCount * 64L);
            StringBuilder sb = new StringBuilder();
            sb.append("PUSH_DS:cb=").append(Long.toHexString(cb.address()))
                    .append(",bp=").append(bindPoint)
                    .append(",layout=").append(Long.toHexString(layout))
                    .append(",set=").append(set)
                    .append(",writes=[");
            for (int i = 0; i < writeCount; i++) {
                if (i > 0) sb.append(';');
                long wOff = i * 64L;
                int sType = writes.get(ValueLayout.JAVA_INT, wOff);
                assertEquals(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, sType,
                        "VkWriteDescriptorSet.sType must be VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET");
                assertEquals(0L, writes.get(ValueLayout.JAVA_LONG, wOff + 8L), "pNext must be NULL");
                assertEquals(0L, writes.get(ValueLayout.JAVA_LONG, wOff + 16L), "dstSet must be 0 for push descriptor");
                int dstBinding = writes.get(ValueLayout.JAVA_INT, wOff + 24L);
                assertEquals(0, writes.get(ValueLayout.JAVA_INT, wOff + 28L), "dstArrayElement must be 0");
                assertEquals(1, writes.get(ValueLayout.JAVA_INT, wOff + 32L), "descriptorCount must be 1");
                int descType = writes.get(ValueLayout.JAVA_INT, wOff + 36L);
                long pImgAddr = writes.get(ValueLayout.JAVA_LONG, wOff + 40L);
                long pBufAddr = writes.get(ValueLayout.JAVA_LONG, wOff + 48L);
                long pTexelAddr = writes.get(ValueLayout.JAVA_LONG, wOff + 56L);
                sb.append("b").append(dstBinding).append(":t").append(descType).append(':');
                if (pBufAddr != 0L) {
                    assertEquals(0L, pImgAddr, "pImageInfo must be NULL for buffer descriptor");
                    assertEquals(0L, pTexelAddr, "pTexelBufferView must be NULL for buffer descriptor");
                    MemorySegment bInfo = MemorySegment.ofAddress(pBufAddr).reinterpret(24L);
                    sb.append("buf=")
                            .append(Long.toHexString(bInfo.get(ValueLayout.JAVA_LONG, 0L)))
                            .append('@').append(bInfo.get(ValueLayout.JAVA_LONG, 8L))
                            .append('+').append(bInfo.get(ValueLayout.JAVA_LONG, 16L));
                } else if (pImgAddr != 0L) {
                    assertEquals(0L, pTexelAddr, "pTexelBufferView must be NULL for image descriptor");
                    MemorySegment iInfo = MemorySegment.ofAddress(pImgAddr).reinterpret(24L);
                    sb.append("img=")
                            .append(Long.toHexString(iInfo.get(ValueLayout.JAVA_LONG, 0L)))
                            .append('/').append(Long.toHexString(iInfo.get(ValueLayout.JAVA_LONG, 8L)))
                            .append(':').append(iInfo.get(ValueLayout.JAVA_INT, 16L));
                } else {
                    assertNotEquals(0L, pTexelAddr, "pTexelBufferView must be non-NULL for texel buffer descriptor");
                    MemorySegment tInfo = MemorySegment.ofAddress(pTexelAddr).reinterpret(8L);
                    sb.append("texel=").append(Long.toHexString(tInfo.get(ValueLayout.JAVA_LONG, 0L)));
                }
            }
            sb.append(']');
            log.add(sb.toString());
        }

        void vkCmdDrawMultiEXT(
                MemorySegment cb,
                int drawCount,
                MemorySegment pVertexInfo,
                int instanceCount,
                int firstInstance,
                int stride
        ) {
            assertEquals(8, stride, "Native decoder must dispatch tightly packed 8-byte VkMultiDrawInfoEXT");
            MemorySegment infos = pVertexInfo.reinterpret(drawCount * 8L);
            StringBuilder sb = new StringBuilder();
            sb.append("DRAW_MULTI:cb=").append(Long.toHexString(cb.address()))
                    .append(",inst=").append(instanceCount)
                    .append(",fi=").append(firstInstance)
                    .append(",draws=[");
            for (int i = 0; i < drawCount; i++) {
                if (i > 0) sb.append(',');
                sb.append(infos.get(ValueLayout.JAVA_INT, i * 8L))
                        .append(':')
                        .append(infos.get(ValueLayout.JAVA_INT, i * 8L + 4L));
            }
            sb.append(']');
            log.add(sb.toString());
        }

        void vkCmdDrawMultiIndexedEXT(
                MemorySegment cb,
                int drawCount,
                MemorySegment pIndexInfo,
                int instanceCount,
                int firstInstance,
                int stride,
                MemorySegment pVertexOffset
        ) {
            assertEquals(12, stride, "Native decoder must dispatch tightly packed 12-byte VkMultiDrawIndexedInfoEXT");
            MemorySegment infos = pIndexInfo.reinterpret(drawCount * 12L);
            StringBuilder sb = new StringBuilder();
            sb.append("DRAW_MULTI_IDX:cb=").append(Long.toHexString(cb.address()))
                    .append(",inst=").append(instanceCount)
                    .append(",fi=").append(firstInstance)
                    .append(",vOff=").append(pVertexOffset.address() != 0L
                            ? pVertexOffset.reinterpret(4L).get(ValueLayout.JAVA_INT, 0L)
                            : "null")
                    .append(",draws=[");
            for (int i = 0; i < drawCount; i++) {
                if (i > 0) sb.append(',');
                sb.append(infos.get(ValueLayout.JAVA_INT, i * 12L))
                        .append(':')
                        .append(infos.get(ValueLayout.JAVA_INT, i * 12L + 4L))
                        .append(':')
                        .append(infos.get(ValueLayout.JAVA_INT, i * 12L + 8L));
            }
            sb.append(']');
            log.add(sb.toString());
        }

        @Override
        public void close() {
            stubArena.close();
        }
    }

    // =========================================================================
    // Part A Tests — Native C + Panama FFM Command-Stream Encoder/Decoder
    // =========================================================================

    @Test
    void nativeLibraryExposesVkCmdStreamSymbol() {
        assertTrue(NativeFfmBridge.isVkCmdStreamAvailable(),
                "libborealium_native.so must load and expose borealium_vk_cmd_stream_execute");
    }

    @Test
    void allTwelveOpcodesRoundTripThroughNativeDecoderInExactOrder() throws Throwable {
        final long cbAddr = 0x10002000L;
        try (MockVkRecorder rec = new MockVkRecorder();
             NativeCommandStreamEncoder enc = rec.createEncoder(4096)) {

            assertTrue(enc.isNativeUsable());
            assertTrue(enc.isActive());

            // 1. BIND_PIPELINE
            assertTrue(enc.encodeBindPipelineRaw(null, cbAddr, 0, 0x1122334455667788L));

            // 2a. BIND_DESCRIPTOR_SETS with odd dynamic offset count (3 -> padded to 16B)
            assertTrue(enc.encodeBindDescriptorSetsRaw(
                    null, cbAddr, 0, 0xAABBCCDDEEFF0011L, 1,
                    new long[]{0x101L, 0x202L}, 2,
                    new int[]{64, 128, 256}, 3));

            // 2b. BIND_DESCRIPTOR_SETS with 0 dynamic offsets (pDynamicOffsets must be NULL)
            assertTrue(enc.encodeBindDescriptorSetsRaw(
                    null, cbAddr, 0, 0x9988776655443322L, 0,
                    new long[]{0x303L}, 1,
                    null, 0));

            // 3a. PUSH_CONSTANTS with direct ByteBuffer sliced at non-zero position (size=12, not 8B-aligned)
            ByteBuffer directBuf = ByteBuffer.allocateDirect(20).order(ByteOrder.nativeOrder());
            directBuf.putInt(0, 999);
            directBuf.putInt(4, 11);
            directBuf.putInt(8, 22);
            directBuf.putInt(12, 33);
            directBuf.position(4).limit(16);
            assertTrue(enc.encodePushConstantsRaw(null, cbAddr, 0x5555L, 0x11, 16, directBuf));
            assertEquals(4, directBuf.position(), "encodePushConstants must not mutate ByteBuffer position");
            assertEquals(16, directBuf.limit(), "encodePushConstants must not mutate ByteBuffer limit");

            // 3b. PUSH_CONSTANTS with heap ByteBuffer (size=8)
            ByteBuffer heapBuf = ByteBuffer.allocate(16).order(ByteOrder.nativeOrder());
            heapBuf.putInt(4, 42);
            heapBuf.putInt(8, -7);
            heapBuf.position(4).limit(12);
            assertTrue(enc.encodePushConstantsRaw(null, cbAddr, 0x6666L, 0x01, 0, heapBuf));
            assertEquals(4, heapBuf.position());

            // 4. BIND_VERTEX_BUFFERS (2 bindings)
            assertTrue(enc.encodeBindVertexBuffersRaw(
                    null, cbAddr, 0,
                    new long[]{0xA001L, 0xA002L},
                    new long[]{0L, 4096L},
                    2));

            // 5. BIND_INDEX_BUFFER
            assertTrue(enc.encodeBindIndexBufferRaw(null, cbAddr, 0xB001L, 512L, 1));

            // 6. SET_VIEWPORT
            assertTrue(enc.encodeSetViewportRaw(null, cbAddr, 0, 1.0f, 2.0f, 1920.0f, 1080.0f, 0.0f, 1.0f));

            // 7. SET_SCISSOR
            assertTrue(enc.encodeSetScissorRaw(null, cbAddr, 0, 10, 20, 800, 600));

            // 8. DRAW
            assertTrue(enc.encodeDrawRaw(null, cbAddr, 36, 4, 0, 2));

            // 9. DRAW_INDEXED with negative vertexOffset
            assertTrue(enc.encodeDrawIndexedRaw(null, cbAddr, 1200, 2, 16, -64, 3));

            // 10. DRAW_INDIRECT
            assertTrue(enc.encodeDrawIndirectRaw(null, cbAddr, 0xC001L, 64L, 5, 16));

            // 11. DRAW_INDEXED_INDIRECT
            assertTrue(enc.encodeDrawIndexedIndirectRaw(null, cbAddr, 0xD001L, 128L, 8, 20));

            // 12. DRAW_INDEXED_INDIRECT_COUNT
            assertTrue(enc.encodeDrawIndexedIndirectCountRaw(
                    null, cbAddr, 0xE001L, 256L, 0xF001L, 16L, 64, 20));

            assertEquals(14, enc.pendingCommandCount());
            assertTrue(enc.pendingBytes() > 0 && (enc.pendingBytes() & 7) == 0);

            int executed = enc.flush();
            assertEquals(14, executed);
            assertEquals(0, enc.pendingCommandCount());
            assertEquals(0, enc.pendingBytes());
            assertEquals(1L, VulkanFastPathConfig.STAT_CMD_STREAM_FLUSHES.get());
            assertEquals(14L, VulkanFastPathConfig.STAT_CMD_STREAM_COMMANDS.get());

            assertEquals(List.of(
                    "BIND_PIPELINE:cb=10002000,bp=0,pipe=1122334455667788",
                    "BIND_DS:cb=10002000,bp=0,layout=aabbccddeeff0011,first=1,sets=[101,202],dyns=[64,128,256]",
                    "BIND_DS:cb=10002000,bp=0,layout=9988776655443322,first=0,sets=[303],dyns=[]",
                    "PUSH_CONST:cb=10002000,layout=5555,stages=17,off=16,size=12,ints=[11,22,33]",
                    "PUSH_CONST:cb=10002000,layout=6666,stages=1,off=0,size=8,ints=[42,-7]",
                    "BIND_VB:cb=10002000,first=0,bufs=[a001@0,a002@4096]",
                    "BIND_IB:cb=10002000,buf=b001,off=512,type=1",
                    "SET_VP:cb=10002000,first=0,cnt=1,vp=1.0,2.0,1920.0,1080.0,0.0,1.0",
                    "SET_SCISSOR:cb=10002000,first=0,cnt=1,rect=10,20,800,600",
                    "DRAW:cb=10002000,36,4,0,2",
                    "DRAW_IDX:cb=10002000,1200,2,16,-64,3",
                    "DRAW_IND:cb=10002000,buf=c001,off=64,cnt=5,stride=16",
                    "DRAW_IDX_IND:cb=10002000,buf=d001,off=128,cnt=8,stride=20",
                    "DRAW_IDX_IND_CNT:cb=10002000,buf=e001,off=256,cntBuf=f001,cntOff=16,max=64,stride=20"
            ), rec.log);
        }
    }

    @Test
    void criticalDowncallValidationErrorsAndAtomicPass1Rejection() throws Throwable {
        try (Arena arena = Arena.ofConfined();
             MockVkRecorder rec = new MockVkRecorder();
             NativeCommandStreamEncoder enc = rec.createEncoder(1024)) {

            MemorySegment cb = MemorySegment.ofAddress(0xDEADBEEFL);
            MemorySegment validDispatch = enc.dispatchTableSegment();
            MemorySegment stream = arena.allocate(256, 64);

            // Empty stream via critical(false) returns 0 cleanly
            assertEquals(0, NativeFfmBridge.executeVkCmdStream(cb, validDispatch, stream, 0));

            // Null args via critical(false)
            assertEquals(NativeCommandStreamEncoder.ERR_NULL_ARG,
                    NativeFfmBridge.executeVkCmdStream(MemorySegment.NULL, validDispatch, stream, 24));
            assertEquals(NativeCommandStreamEncoder.ERR_NULL_ARG,
                    NativeFfmBridge.executeVkCmdStream(cb, MemorySegment.NULL, stream, 24));
            assertEquals(NativeCommandStreamEncoder.ERR_NULL_ARG,
                    NativeFfmBridge.executeVkCmdStream(cb, validDispatch, MemorySegment.NULL, 24));

            // ABI mismatch via critical(false)
            MemorySegment badAbi = arena.allocate(NativeCommandStreamEncoder.DISPATCH_TABLE_BYTES, 8);
            badAbi.set(ValueLayout.JAVA_INT, NativeCommandStreamEncoder.DISPATCH_OFF_ABI_VERSION, 999);
            assertEquals(NativeCommandStreamEncoder.ERR_ABI_MISMATCH,
                    NativeFfmBridge.executeVkCmdStream(cb, badAbi, stream, 24));

            // Alignment checks (unaligned byteLen and unaligned stream pointer) via critical(false)
            assertEquals(NativeCommandStreamEncoder.ERR_ALIGNMENT,
                    NativeFfmBridge.executeVkCmdStream(cb, validDispatch, stream, 12));
            assertEquals(NativeCommandStreamEncoder.ERR_ALIGNMENT,
                    NativeFfmBridge.executeVkCmdStream(cb, validDispatch, stream.asSlice(4, 32), 24));

            // Atomic Pass-1 test: Packet #1 is a valid OP_DRAW (24B), Packet #2 is unknown opcode 99 (8B)
            stream.set(ValueLayout.JAVA_SHORT, 0L, NativeCommandStreamEncoder.OP_DRAW);
            stream.set(ValueLayout.JAVA_SHORT, 2L, (short) 0);
            stream.set(ValueLayout.JAVA_INT, 4L, 24);
            stream.set(ValueLayout.JAVA_INT, 8L, 6);
            stream.set(ValueLayout.JAVA_INT, 12L, 1);
            stream.set(ValueLayout.JAVA_INT, 16L, 0);
            stream.set(ValueLayout.JAVA_INT, 20L, 0);

            stream.set(ValueLayout.JAVA_SHORT, 24L, (short) 99);
            stream.set(ValueLayout.JAVA_SHORT, 26L, (short) 0);
            stream.set(ValueLayout.JAVA_INT, 28L, 8);

            assertEquals(NativeCommandStreamEncoder.ERR_UNKNOWN_OPCODE,
                    NativeFfmBridge.executeVkCmdStreamNonCritical(cb, validDispatch, stream, 32));
            assertTrue(rec.log.isEmpty(),
                    "Atomic Pass 1 must reject unknown opcode before issuing ANY earlier valid packets");

            // Bounds overflow: packet claims 40 bytes when only 32 remain
            stream.set(ValueLayout.JAVA_SHORT, 24L, NativeCommandStreamEncoder.OP_DRAW);
            stream.set(ValueLayout.JAVA_INT, 28L, 40);
            assertEquals(NativeCommandStreamEncoder.ERR_BOUNDS,
                    NativeFfmBridge.executeVkCmdStream(cb, validDispatch, stream, 32));

            // Invalid packet size for OP_DRAW (16 instead of 24)
            stream.set(ValueLayout.JAVA_SHORT, 24L, NativeCommandStreamEncoder.OP_DRAW);
            stream.set(ValueLayout.JAVA_INT, 28L, 16);
            assertEquals(NativeCommandStreamEncoder.ERR_INVALID_PACKET,
                    NativeFfmBridge.executeVkCmdStream(cb, validDispatch, stream, 40));

            // Non-zero reserved header aux field rejected
            stream.set(ValueLayout.JAVA_SHORT, 0L, NativeCommandStreamEncoder.OP_DRAW);
            stream.set(ValueLayout.JAVA_SHORT, 2L, (short) 1);
            stream.set(ValueLayout.JAVA_INT, 4L, 24);
            assertEquals(NativeCommandStreamEncoder.ERR_INVALID_PACKET,
                    NativeFfmBridge.executeVkCmdStream(cb, validDispatch, stream, 24));

            // Null dispatch function pointer rejected
            MemorySegment nullDrawDispatch = arena.allocate(NativeCommandStreamEncoder.DISPATCH_TABLE_BYTES, 8);
            nullDrawDispatch.set(ValueLayout.JAVA_INT, 0L, NativeCommandStreamEncoder.ABI_VERSION);
            stream.set(ValueLayout.JAVA_SHORT, 2L, (short) 0);
            assertEquals(NativeCommandStreamEncoder.ERR_NULL_DISPATCH,
                    NativeFfmBridge.executeVkCmdStream(cb, nullDrawDispatch, stream, 24));
        }
    }

    @Test
    void autoFlushOnCapacityOverflowAndCommandBufferSwitchPreservesExactOrder() throws Throwable {
        final long cb1 = 0x1000L;
        final long cb2 = 0x2000L;
        try (MockVkRecorder rec = new MockVkRecorder();
             NativeCommandStreamEncoder enc = rec.createEncoder(NativeCommandStreamEncoder.MIN_STREAM_CAPACITY_BYTES)) {

            // 512B buffer fits 21 OP_DRAW packets (21 * 24 = 504B); 200 draws forces ~10 auto-flushes.
            for (int i = 0; i < 200; i++) {
                assertTrue(enc.encodeDrawRaw(null, cb1, 3 + i, 1, i, 0));
            }
            // Switch to cb2 must auto-flush all remaining cb1 packets first!
            assertTrue(enc.encodeDrawRaw(null, cb2, 999, 2, 7, 1));
            enc.flush();

            assertEquals(201, rec.log.size());
            for (int i = 0; i < 200; i++) {
                assertEquals("DRAW:cb=1000," + (3 + i) + ",1," + i + ",0", rec.log.get(i));
            }
            assertEquals("DRAW:cb=2000,999,2,7,1", rec.log.get(200));
            assertTrue(VulkanFastPathConfig.STAT_CMD_STREAM_FLUSHES.get() >= 10L);
            assertEquals(201L, VulkanFastPathConfig.STAT_CMD_STREAM_COMMANDS.get());
        }
    }

    @Test
    void liveDisableToggleAndSgvulkaniteDeferralFlushPriorCommandsBeforeReturningFalse() throws Throwable {
        final long cb = 0x3000L;
        try (MockVkRecorder rec = new MockVkRecorder();
             NativeCommandStreamEncoder enc = rec.createEncoder(1024)) {

            assertTrue(enc.encodeDrawRaw(null, cb, 3, 1, 0, 0));
            assertTrue(enc.encodeDrawRaw(null, cb, 6, 1, 3, 0));
            assertEquals(2, enc.pendingCommandCount());

            // Live toggle OFF mid-pass: next encode MUST flush the 2 buffered draws before returning false!
            VulkanFastPathConfig.nativeCommandStream = false;
            assertFalse(enc.encodeDrawRaw(null, cb, 9, 1, 6, 0));
            assertEquals(0, enc.pendingCommandCount());
            assertEquals(List.of("DRAW:cb=3000,3,1,0,0", "DRAW:cb=3000,6,1,3,0"), rec.log);

            // Re-enable and verify sgvulkanite deferral also flushes prior commands cleanly
            VulkanFastPathConfig.nativeCommandStream = true;
            assertTrue(enc.encodeDrawRaw(null, cb, 12, 1, 9, 0));
            assertEquals(1, enc.pendingCommandCount());

            TexelBufferViewCache.setSgvulkaniteLoadedForTest(true);
            assertFalse(enc.isActive());
            assertFalse(enc.encodeDrawRaw(null, cb, 15, 1, 12, 0));
            assertEquals(0, enc.pendingCommandCount());
            assertEquals(3, rec.log.size());
            assertEquals("DRAW:cb=3000,12,1,9,0", rec.log.get(2));
        }
    }

    @Test
    void nativeFailureAndUnavailableModeTriggerAtomicFallbackReplayWithZeroDroppedCommands() {
        AtomicInteger fallbackCalls = new AtomicInteger(0);
        AtomicInteger fallbackBytes = new AtomicInteger(0);

        // 1. Force native unavailable -> encoder stays inactive, never drops commands
        try (NativeCommandStreamEncoder unavailable = NativeCommandStreamEncoder.createForTest(
                1024, false, false,
                (cb, seg, len) -> {
                    fallbackCalls.incrementAndGet();
                    fallbackBytes.addAndGet(len);
                    return 1;
                },
                1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1)) {
            assertFalse(unavailable.isNativeUsable());
            assertFalse(unavailable.isActive());
            assertFalse(unavailable.encodeDrawRaw(null, 0x4000L, 6, 1, 0, 0));
        }

        // 2. Corrupt ABI version on an active encoder -> native returns ERR_ABI_MISMATCH,
        //    encoder latches runtimeCmdStreamFallback and replays buffered stream via fallback sink!
        try (NativeCommandStreamEncoder corrupted = NativeCommandStreamEncoder.createForTest(
                1024, false, true,
                (cb, seg, len) -> {
                    fallbackCalls.incrementAndGet();
                    fallbackBytes.addAndGet(len);
                    assertEquals(0x5000L, cb);
                    assertEquals(48, len); // 2 * 24B OP_DRAW
                    return 2;
                },
                1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1)) {
            assertTrue(corrupted.encodeDrawRaw(null, 0x5000L, 6, 1, 0, 0));
            assertTrue(corrupted.encodeDrawRaw(null, 0x5000L, 12, 1, 6, 0));

            // Inject bad ABI version right before flush to simulate native validation failure
            corrupted.dispatchTableSegment().set(
                    ValueLayout.JAVA_INT, NativeCommandStreamEncoder.DISPATCH_OFF_ABI_VERSION, 42);

            int replayed = corrupted.flush();
            assertEquals(2, replayed);
            assertEquals(1, fallbackCalls.get());
            assertEquals(48, fallbackBytes.get());
            assertTrue(VulkanFastPathConfig.runtimeCmdStreamFallback);
            assertEquals(1L, VulkanFastPathConfig.STAT_CMD_STREAM_FALLBACKS.get());
            assertFalse(VulkanFastPathConfig.isNativeCommandStreamEnabled());
            assertFalse(corrupted.isActive());
        }
    }

    // =========================================================================
    // Part B Tests — Wayland Present Policy & AsyncPresentQueue + VulkanQueueSync
    // =========================================================================

    @Test
    void waylandPresentPolicySelectsOptimalModeAndClampsMinImageCount() {
        Set<GpuSurface.PresentMode> allModes = EnumSet.allOf(GpuSurface.PresentMode.class);
        Set<GpuSurface.PresentMode> noImmediate = EnumSet.of(
                GpuSurface.PresentMode.MAILBOX, GpuSurface.PresentMode.FIFO_RELAXED, GpuSurface.PresentMode.FIFO);
        Set<GpuSurface.PresentMode> fifoOnly = EnumSet.of(GpuSurface.PresentMode.FIFO);
        Set<GpuSurface.PresentMode> relaxedOnly = EnumSet.of(GpuSurface.PresentMode.FIFO_RELAXED);

        // VSync ON -> FIFO preferred, fallback FIFO_RELAXED
        assertEquals(GpuSurface.PresentMode.FIFO, WaylandPresentPolicy.selectPresentMode(allModes, true));
        assertEquals(GpuSurface.PresentMode.FIFO, WaylandPresentPolicy.selectPresentMode(noImmediate, true));
        assertEquals(GpuSurface.PresentMode.FIFO_RELAXED, WaylandPresentPolicy.selectPresentMode(relaxedOnly, true));

        // VSync OFF -> IMMEDIATE > MAILBOX > FIFO_RELAXED > FIFO
        assertEquals(GpuSurface.PresentMode.IMMEDIATE, WaylandPresentPolicy.selectPresentMode(allModes, false));
        assertEquals(GpuSurface.PresentMode.MAILBOX, WaylandPresentPolicy.selectPresentMode(noImmediate, false));
        assertEquals(GpuSurface.PresentMode.FIFO_RELAXED, WaylandPresentPolicy.selectPresentMode(relaxedOnly, false));
        assertEquals(GpuSurface.PresentMode.FIFO, WaylandPresentPolicy.selectPresentMode(fifoOnly, false));

        assertThrows(IllegalStateException.class,
                () -> WaylandPresentPolicy.selectPresentMode(Collections.emptyList(), false));

        // minImageCount clamping across capsMin / capsMax combinations
        // Wayland Mesa WSI: capsMin=2, capsMax=0 (unlimited -> cap at 6) -> 4 for IMMEDIATE/MAILBOX, 3 for FIFO
        assertEquals(4, WaylandPresentPolicy.selectMinImageCount(GpuSurface.PresentMode.IMMEDIATE, 2, 0, true));
        assertEquals(4, WaylandPresentPolicy.selectMinImageCount(GpuSurface.PresentMode.MAILBOX, 2, 0, true));
        assertEquals(3, WaylandPresentPolicy.selectMinImageCount(GpuSurface.PresentMode.FIFO, 2, 0, true));

        // Respect capsMax < 4 (e.g., capsMin=2, capsMax=3 -> 3; capsMin=2, capsMax=2 -> 2)
        assertEquals(3, WaylandPresentPolicy.selectMinImageCount(GpuSurface.PresentMode.IMMEDIATE, 2, 3, true));
        assertEquals(2, WaylandPresentPolicy.selectMinImageCount(GpuSurface.PresentMode.MAILBOX, 2, 2, true));

        // Respect capsMin > 4 (e.g., capsMin=5, capsMax=6 -> 5; capsMin=8, capsMax=0 -> 8)
        assertEquals(5, WaylandPresentPolicy.selectMinImageCount(GpuSurface.PresentMode.IMMEDIATE, 5, 6, true));
        assertEquals(8, WaylandPresentPolicy.selectMinImageCount(GpuSurface.PresentMode.MAILBOX, 8, 0, true));

        // Optimization disabled -> targets vanilla 3 clamped to [capsMin, capsMax]
        assertEquals(3, WaylandPresentPolicy.selectMinImageCount(GpuSurface.PresentMode.IMMEDIATE, 2, 6, false));
        assertEquals(5, WaylandPresentPolicy.selectMinImageCount(GpuSurface.PresentMode.IMMEDIATE, 5, 6, false));
    }

    @Test
    void asyncPresentQueueAndVulkanQueueSyncSurvive1600ConcurrentSubmitsWithZeroRacesOrUaf() throws Exception {
        final long sharedQueueHandle = 0x7F00_0001L;
        final int totalFrames = 1600;
        final int baselineAsyncCount = VulkanQueueSync.activeAsyncPresentCount();

        AtomicInteger activeQueueOps = new AtomicInteger(0);
        AtomicInteger maxConcurrentQueueOps = new AtomicInteger(0);
        AtomicLong liveSwapchainHandle = new AtomicLong(1000L);
        AtomicBoolean sawDestroyedSwapchainUaf = new AtomicBoolean(false);
        AtomicInteger executedPresents = new AtomicInteger(0);
        CopyOnWriteArrayList<String> anomalies = new CopyOnWriteArrayList<>();

        AsyncPresentQueue asyncPresent = new AsyncPresentQueue(sharedQueueHandle, (swapchain, waitSem, imgIdx) -> {
            int concurrent = activeQueueOps.incrementAndGet();
            maxConcurrentQueueOps.accumulateAndGet(concurrent, Math::max);
            try {
                if (concurrent != 1) {
                    anomalies.add("Concurrent VkQueue access detected during present: " + concurrent);
                }
                if (swapchain != liveSwapchainHandle.get()) {
                    sawDestroyedSwapchainUaf.set(true);
                    anomalies.add("UAF: presented stale swapchain " + swapchain
                            + " while live=" + liveSwapchainHandle.get());
                }
                int count = executedPresents.incrementAndGet();
                // Simulate brief WSI work so render thread actively contends with present thread
                if ((count & 15) == 0) {
                    Thread.yield();
                }
                if (count == 400) {
                    return KHRSwapchain.VK_SUBOPTIMAL_KHR;
                }
                if (count == 900) {
                    return KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR;
                }
                return VK10.VK_SUCCESS;
            } finally {
                activeQueueOps.decrementAndGet();
            }
        });

        assertEquals(baselineAsyncCount + 1, VulkanQueueSync.activeAsyncPresentCount());
        assertTrue(VulkanQueueSync.hasActiveAsyncPresent());

        int sawSuboptimalCount = 0;
        int sawOutOfDateCount = 0;

        try {
            ReentrantLock queueLock = VulkanQueueSync.lockForQueue(sharedQueueHandle);

            for (int frame = 1; frame <= totalFrames; frame++) {
                // 1. Simulate acquireNextTexture() HEAD: drain + consume async status
                int acquireStatus = asyncPresent.drainAndConsumeStatus();
                if (acquireStatus == KHRSwapchain.VK_SUBOPTIMAL_KHR) {
                    sawSuboptimalCount++;
                    // Recreate swapchain safely via drainAndAdvanceGeneration()
                    asyncPresent.drainAndAdvanceGeneration();
                    liveSwapchainHandle.incrementAndGet();
                    assertFalse(asyncPresent.isCurrentGenerationSuboptimalOrOutOfDate(),
                            "Generation advance must clear suboptimal flag");
                } else if (acquireStatus == KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR) {
                    sawOutOfDateCount++;
                    asyncPresent.drainAndAdvanceGeneration();
                    liveSwapchainHandle.incrementAndGet();
                    assertFalse(asyncPresent.isCurrentGenerationSuboptimalOrOutOfDate());
                }

                // 2. Simulate vkQueueSubmit2KHR under VulkanQueueSync lock
                queueLock.lock();
                try {
                    int concurrent = activeQueueOps.incrementAndGet();
                    maxConcurrentQueueOps.accumulateAndGet(concurrent, Math::max);
                    if (concurrent != 1) {
                        anomalies.add("Concurrent VkQueue access detected during submit at frame " + frame);
                    }
                    activeQueueOps.decrementAndGet();
                } finally {
                    queueLock.unlock();
                }

                // 3. Dispatch async present for this frame
                long sc = liveSwapchainHandle.get();
                int rc = asyncPresent.submitPresent(sc, 0x9000L + (frame & 3), frame & 3);
                assertEquals(VK10.VK_SUCCESS, rc);

                // 4. Overlap another queue submit immediately AFTER submitPresent (concurrent with worker!)
                queueLock.lock();
                try {
                    int concurrent = activeQueueOps.incrementAndGet();
                    maxConcurrentQueueOps.accumulateAndGet(concurrent, Math::max);
                    if (concurrent != 1) {
                        anomalies.add("Concurrent VkQueue access detected during overlapping submit at frame " + frame);
                    }
                    activeQueueOps.decrementAndGet();
                } finally {
                    queueLock.unlock();
                }

                // 5. Periodically simulate VulkanQueue.waitIdle() (drain BEFORE queueLock -> deadlock-free!)
                if ((frame % 250) == 0) {
                    VulkanQueueSync.drainPendingPresents(sharedQueueHandle);
                    queueLock.lock();
                    try {
                        int concurrent = activeQueueOps.incrementAndGet();
                        maxConcurrentQueueOps.accumulateAndGet(concurrent, Math::max);
                        if (concurrent != 1) {
                            anomalies.add("Concurrent VkQueue access detected during waitIdle at frame " + frame);
                        }
                        activeQueueOps.decrementAndGet();
                    } finally {
                        queueLock.unlock();
                    }
                }

                // 6. Periodically simulate window resize (destroySwapchain -> drainAndAdvanceGeneration)
                if (frame == 600 || frame == 1200) {
                    asyncPresent.drainAndAdvanceGeneration();
                    liveSwapchainHandle.incrementAndGet();
                }
            }

            asyncPresent.drain();
        } finally {
            asyncPresent.shutdown();
        }

        assertTrue(anomalies.isEmpty(), "Unexpected concurrency/UAF anomalies: " + anomalies);
        assertEquals(1, maxConcurrentQueueOps.get(),
                "VkQueue must NEVER have >1 concurrent host operation across submit/present/waitIdle");
        assertFalse(sawDestroyedSwapchainUaf.get(),
                "No destroyed/old-generation swapchain handle may ever be presented");
        assertEquals(totalFrames, executedPresents.get());
        assertEquals(1, sawSuboptimalCount, "Injected VK_SUBOPTIMAL_KHR must be observed exactly once");
        assertEquals(1, sawOutOfDateCount, "Injected VK_ERROR_OUT_OF_DATE_KHR must be observed exactly once");
        assertTrue(asyncPresent.isShutdown());
        assertEquals(AsyncPresentQueue.RESULT_QUEUE_SHUTDOWN,
                asyncPresent.submitPresent(liveSwapchainHandle.get(), 1L, 0));
        assertEquals(baselineAsyncCount, VulkanQueueSync.activeAsyncPresentCount(),
                "shutdown() must unregister cleanly from VulkanQueueSync");
        assertEquals(totalFrames, VulkanFastPathConfig.STAT_ASYNC_PRESENTS_DISPATCHED.get());
    }

    @Test
    void asyncPresentFailsFastOnOutOfDateGenerationWithoutDispatchingToDeadSwapchain() {
        final long queueHandle = 0x7F00_0002L;
        AtomicInteger calls = new AtomicInteger(0);
        AsyncPresentQueue queue = new AsyncPresentQueue(queueHandle, (sc, sem, idx) -> {
            calls.incrementAndGet();
            return KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR;
        });
        try {
            assertEquals(VK10.VK_SUCCESS, queue.submitPresent(0x111L, 0x222L, 0));
            queue.drain();
            assertTrue(queue.isCurrentGenerationSuboptimalOrOutOfDate());

            // Second submit on the SAME generation without drainAndConsumeStatus must report OUT_OF_DATE
            // immediately without invoking PresentAction a second time on the dead swapchain.
            int rc = queue.submitPresent(0x111L, 0x223L, 1);
            assertEquals(KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR, rc);
            assertEquals(1, calls.get(), "Dead swapchain must not receive a second vkQueuePresentKHR");

            // Advancing generation clears stale status cleanly
            queue.drainAndAdvanceGeneration();
            assertFalse(queue.isCurrentGenerationSuboptimalOrOutOfDate());
            assertEquals(VK10.VK_SUCCESS, queue.drainAndConsumeStatus());
        } finally {
            queue.shutdown();
        }
    }

    @Test
    void debugCallbackGuardAndTtsBatchCapRouteOffCriticalDowncallSafely() throws Throwable {
        // An encoder configured with useCriticalDowncall=true using Java upcallStub mocks would
        // violate Panama's critical-upcall rule UNLESS debugCallbackActive or >CRITICAL_MAX_COMMANDS
        // routes through the normal non-critical downcall!
        final long cbAddr = 0x8000L;
        try (MockVkRecorder rec = new MockVkRecorder();
             NativeCommandStreamEncoder enc = NativeCommandStreamEncoder.createForTest(
                     8192,
                     true, // production critical-enabled flag
                     true,
                     null,
                     rec.pfnBindPipeline,
                     rec.pfnBindDescriptorSets,
                     rec.pfnPushConstants,
                     rec.pfnBindVertexBuffers,
                     rec.pfnBindIndexBuffer,
                     rec.pfnSetViewport,
                     rec.pfnSetScissor,
                     rec.pfnDraw,
                     rec.pfnDrawIndexed,
                     rec.pfnDrawIndirect,
                     rec.pfnDrawIndexedIndirect,
                     rec.pfnDrawIndexedIndirectCount)) {

            // 1. With vulkanDebugCallbackActive=true, even a 1-draw batch routes off critical(false).
            VulkanFastPathConfig.vulkanDebugCallbackActive = true;
            assertTrue(enc.encodeDrawRaw(null, cbAddr, 6, 1, 0, 0));
            assertEquals(1, enc.flush());
            assertEquals(1, rec.log.size());

            // 2. With vulkanDebugCallbackActive=false and > CRITICAL_MAX_COMMANDS (257 draws),
            //    TTSP cap routes off critical(false) to normal downcall cleanly.
            assertEquals(256, NativeCommandStreamEncoder.DEFAULT_CRITICAL_MAX_COMMANDS);
            assertEquals(256, NativeCommandStreamEncoder.parseCriticalMaxCommands(null));
            assertEquals(256, NativeCommandStreamEncoder.parseCriticalMaxCommands("  "));
            assertEquals(256, NativeCommandStreamEncoder.parseCriticalMaxCommands("abc"));
            assertEquals(0, NativeCommandStreamEncoder.parseCriticalMaxCommands("-5"));
            assertEquals(64, NativeCommandStreamEncoder.parseCriticalMaxCommands(" 64 "));
            assertEquals(NativeCommandStreamEncoder.MAX_CRITICAL_MAX_COMMANDS,
                    NativeCommandStreamEncoder.parseCriticalMaxCommands("999999"));
            VulkanFastPathConfig.vulkanDebugCallbackActive = false;
            int bigBatch = NativeCommandStreamEncoder.CRITICAL_MAX_COMMANDS + 1;
            for (int i = 0; i < bigBatch; i++) {
                assertTrue(enc.encodeDrawRaw(null, cbAddr, 3 + i, 1, 0, 0));
            }
            assertEquals(bigBatch, enc.flush());
            assertEquals(1 + bigBatch, rec.log.size());

            // 3. Negative scissor coordinates safely fall back (return false)
            assertFalse(enc.encodeSetScissorRaw(null, cbAddr, 0, -1, 0, 100, 100));
            assertFalse(enc.encodeSetScissorRaw(null, cbAddr, 0, 0, -5, 100, 100));
        }
    }

    @Test
    void javaFallbackValidatorMatchesNativeAtomicityAndRejectsMalformedStreams() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment seg = arena.allocate(128, 64);

            // Empty stream is valid (0 commands)
            assertEquals(0, NativeCommandStreamEncoder.validateStream(seg, 0));
            assertEquals(0, NativeCommandStreamEncoder.replayStreamViaLwjgl(null, seg, 0));

            // Valid 2-packet stream: OP_DRAW (24B) + OP_DRAW_INDEXED (32B) = 56B
            seg.set(ValueLayout.JAVA_SHORT, 0L, NativeCommandStreamEncoder.OP_DRAW);
            seg.set(ValueLayout.JAVA_SHORT, 2L, (short) 0);
            seg.set(ValueLayout.JAVA_INT, 4L, 24);
            seg.set(ValueLayout.JAVA_SHORT, 24L, NativeCommandStreamEncoder.OP_DRAW_INDEXED);
            seg.set(ValueLayout.JAVA_SHORT, 26L, (short) 0);
            seg.set(ValueLayout.JAVA_INT, 28L, 32);
            assertEquals(2, NativeCommandStreamEncoder.validateStream(seg, 56));

            // Null VkCommandBuffer for non-empty replay throws explicitly (never silently drops)
            assertThrows(IllegalArgumentException.class,
                    () -> NativeCommandStreamEncoder.replayStreamViaLwjgl(null, seg, 56));

            // Unknown opcode throws IllegalStateException
            seg.set(ValueLayout.JAVA_SHORT, 24L, (short) 77);
            assertThrows(IllegalStateException.class,
                    () -> NativeCommandStreamEncoder.validateStream(seg, 56));

            // Misaligned byteLen throws IllegalStateException
            assertThrows(IllegalStateException.class,
                    () -> NativeCommandStreamEncoder.validateStream(seg, 20));
        }
    }

    @Test
    void pushDescriptorsAndMultiDrawOpcodesRoundTripWithStrideCompactionAndAbortSafety() throws Throwable {
        final long cbAddr = 0x20004000L;
        try (MockVkRecorder rec = new MockVkRecorder();
             NativeCommandStreamEncoder enc = rec.createEncoder(4096);
             Arena scratch = Arena.ofConfined()) {

            assertTrue(enc.hasPushDescriptorSetSupport());
            assertTrue(enc.hasDrawMultiSupport());
            assertTrue(enc.hasDrawMultiIndexedSupport());

            // 1. Mixed UBO + COMBINED_IMAGE_SAMPLER + UNIFORM_TEXEL_BUFFER push descriptor packet
            int pktOff = enc.beginPushDescriptorSetRaw(null, cbAddr, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, 0xCAFE0001L, 0, 3);
            assertTrue(pktOff >= 0);
            enc.writePushDescriptorBuffer(pktOff, 0, 0, VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, 0xB001L, 256L, 512L);
            enc.writePushDescriptorImage(pktOff, 1, 3, VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                    0x5A01L, 0x1A01L, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            enc.writePushDescriptorTexelBuffer(pktOff, 2, 5, VK10.VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER, 0x7E01BEEFL);
            enc.commitPushDescriptorSet(pktOff, 3);
            assertEquals(1, enc.pendingCommandCount());

            // 2. Begin and abort a push descriptor packet: must leave 0 partial packet in stream
            int bytesBeforeAbort = enc.pendingBytes();
            int abortedOff = enc.beginPushDescriptorSetRaw(null, cbAddr, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, 0xCAFE0002L, 0, 1);
            assertEquals(bytesBeforeAbort, abortedOff);
            enc.abortPushDescriptorSet();
            assertEquals(1, enc.pendingCommandCount());
            assertEquals(bytesBeforeAbort, enc.pendingBytes());

            // 3. DRAW_MULTI_EXT with non-tight stride (16 bytes instead of 8 -> compacted to 8B tightly packed)
            MemorySegment multiVert = scratch.allocate(3 * 16L, 8);
            multiVert.set(ValueLayout.JAVA_INT, 0L, 0);
            multiVert.set(ValueLayout.JAVA_INT, 4L, 24);
            multiVert.set(ValueLayout.JAVA_INT, 16L, 24);
            multiVert.set(ValueLayout.JAVA_INT, 20L, 36);
            multiVert.set(ValueLayout.JAVA_INT, 32L, 60);
            multiVert.set(ValueLayout.JAVA_INT, 36L, 12);
            assertTrue(enc.encodeDrawMultiEXTRaw(null, cbAddr, 3, multiVert.address(), 2, 5, 16));

            // 4. DRAW_MULTI_INDEXED_EXT with odd drawCount=3 (36B payload -> 40B aligned), non-tight stride=16, NULL pVertexOffset
            MemorySegment multiIdx = scratch.allocate(3 * 16L, 8);
            multiIdx.set(ValueLayout.JAVA_INT, 0L, 0);
            multiIdx.set(ValueLayout.JAVA_INT, 4L, 6);
            multiIdx.set(ValueLayout.JAVA_INT, 8L, -10);
            multiIdx.set(ValueLayout.JAVA_INT, 16L, 6);
            multiIdx.set(ValueLayout.JAVA_INT, 20L, 12);
            multiIdx.set(ValueLayout.JAVA_INT, 24L, 20);
            multiIdx.set(ValueLayout.JAVA_INT, 32L, 18);
            multiIdx.set(ValueLayout.JAVA_INT, 36L, 18);
            multiIdx.set(ValueLayout.JAVA_INT, 40L, -5);
            assertTrue(enc.encodeDrawMultiIndexedEXTRaw(null, cbAddr, 3, multiIdx.address(), 1, 0, 16, 0L));

            // 5. DRAW_MULTI_INDEXED_EXT with even drawCount=2, tight stride=12, non-NULL pVertexOffset=-128
            MemorySegment multiIdxTight = scratch.allocate(2 * 12L, 8);
            multiIdxTight.set(ValueLayout.JAVA_INT, 0L, 100);
            multiIdxTight.set(ValueLayout.JAVA_INT, 4L, 30);
            multiIdxTight.set(ValueLayout.JAVA_INT, 8L, 0);
            multiIdxTight.set(ValueLayout.JAVA_INT, 12L, 130);
            multiIdxTight.set(ValueLayout.JAVA_INT, 16L, 42);
            multiIdxTight.set(ValueLayout.JAVA_INT, 20L, 0);
            MemorySegment pVtxOff = scratch.allocate(4L, 4);
            pVtxOff.set(ValueLayout.JAVA_INT, 0L, -128);
            assertTrue(enc.encodeDrawMultiIndexedEXTRaw(null, cbAddr, 2, multiIdxTight.address(), 4, 1, 12, pVtxOff.address()));

            assertEquals(4, enc.pendingCommandCount());
            assertEquals(4, NativeCommandStreamEncoder.validateStream(enc.streamSegment(), enc.pendingBytes()));

            int executed = enc.flush();
            assertEquals(4, executed);
            assertEquals(List.of(
                    "PUSH_DS:cb=20004000,bp=0,layout=cafe0001,set=0,writes=[b0:t6:buf=b001@256+512;b3:t1:img=5a01/1a01:5;b5:t4:texel=7e01beef]",
                    "DRAW_MULTI:cb=20004000,inst=2,fi=5,draws=[0:24,24:36,60:12]",
                    "DRAW_MULTI_IDX:cb=20004000,inst=1,fi=0,vOff=null,draws=[0:6:-10,6:12:20,18:18:-5]",
                    "DRAW_MULTI_IDX:cb=20004000,inst=4,fi=1,vOff=-128,draws=[100:30:0,130:42:0]"
            ), rec.log);
        }
    }

    @Test
    void pushDescriptorAndMultiDrawInvalidPacketsRejectedAtomicallyByNativeAndJavaValidator() throws Throwable {
        try (Arena arena = Arena.ofConfined();
             MockVkRecorder rec = new MockVkRecorder();
             NativeCommandStreamEncoder enc = rec.createEncoder(1024)) {

            MemorySegment cb = MemorySegment.ofAddress(0x30006000L);
            MemorySegment dispatch = enc.dispatchTableSegment();
            MemorySegment stream = arena.allocate(256, 64);

            // Packet 1: valid OP_DRAW (24B), Packet 2: OP_PUSH_DESCRIPTOR_SET with invalid STORAGE_TEXEL_BUFFER (5)
            stream.set(ValueLayout.JAVA_SHORT, 0L, NativeCommandStreamEncoder.OP_DRAW);
            stream.set(ValueLayout.JAVA_SHORT, 2L, (short) 0);
            stream.set(ValueLayout.JAVA_INT, 4L, 24);
            stream.set(ValueLayout.JAVA_INT, 8L, 6);
            stream.set(ValueLayout.JAVA_INT, 12L, 1);

            stream.set(ValueLayout.JAVA_SHORT, 24L, NativeCommandStreamEncoder.OP_PUSH_DESCRIPTOR_SET);
            stream.set(ValueLayout.JAVA_SHORT, 26L, (short) 0);
            stream.set(ValueLayout.JAVA_INT, 28L, 64); // 32 + 1*32
            stream.set(ValueLayout.JAVA_INT, 32L, 0);
            stream.set(ValueLayout.JAVA_INT, 36L, 0);
            stream.set(ValueLayout.JAVA_INT, 40L, 1);
            stream.set(ValueLayout.JAVA_INT, 44L, 0);
            stream.set(ValueLayout.JAVA_LONG, 48L, 0x1234L);
            stream.set(ValueLayout.JAVA_INT, 56L, 0);
            stream.set(ValueLayout.JAVA_INT, 60L, VK10.VK_DESCRIPTOR_TYPE_STORAGE_TEXEL_BUFFER);
            stream.set(ValueLayout.JAVA_LONG, 64L, 0x7E01L);
            stream.set(ValueLayout.JAVA_LONG, 72L, 0L);
            stream.set(ValueLayout.JAVA_LONG, 80L, 0L);

            assertEquals(NativeCommandStreamEncoder.ERR_INVALID_PACKET,
                    NativeFfmBridge.executeVkCmdStreamNonCritical(cb, dispatch, stream, 88));
            assertTrue(rec.log.isEmpty(), "Atomic Pass-1 must prevent Packet 1 from running when Packet 2 is invalid");
            assertThrows(IllegalStateException.class,
                    () -> NativeCommandStreamEncoder.validateStream(stream, 88));

            // UNIFORM_TEXEL_BUFFER with null VkBufferView handle (0L) must be rejected atomically
            stream.set(ValueLayout.JAVA_INT, 60L, VK10.VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER);
            stream.set(ValueLayout.JAVA_LONG, 64L, 0L);
            assertEquals(NativeCommandStreamEncoder.ERR_INVALID_PACKET,
                    NativeFfmBridge.executeVkCmdStreamNonCritical(cb, dispatch, stream, 88));
            assertTrue(rec.log.isEmpty());
            assertThrows(IllegalStateException.class,
                    () -> NativeCommandStreamEncoder.validateStream(stream, 88));

            // UNIFORM_TEXEL_BUFFER with non-zero reserved h1/extra must be rejected atomically
            stream.set(ValueLayout.JAVA_LONG, 64L, 0x7E01L);
            stream.set(ValueLayout.JAVA_LONG, 72L, 1L);
            assertEquals(NativeCommandStreamEncoder.ERR_INVALID_PACKET,
                    NativeFfmBridge.executeVkCmdStreamNonCritical(cb, dispatch, stream, 88));
            assertTrue(rec.log.isEmpty());
            assertThrows(IllegalStateException.class,
                    () -> NativeCommandStreamEncoder.validateStream(stream, 88));
            stream.set(ValueLayout.JAVA_LONG, 72L, 0L);
            stream.set(ValueLayout.JAVA_LONG, 80L, 1L);
            assertEquals(NativeCommandStreamEncoder.ERR_INVALID_PACKET,
                    NativeFfmBridge.executeVkCmdStreamNonCritical(cb, dispatch, stream, 88));
            assertTrue(rec.log.isEmpty());
            assertThrows(IllegalStateException.class,
                    () -> NativeCommandStreamEncoder.validateStream(stream, 88));
            stream.set(ValueLayout.JAVA_LONG, 80L, 0L);

            // Invalid has_vertex_offset = 2 on OP_DRAW_MULTI_INDEXED_EXT
            stream.set(ValueLayout.JAVA_SHORT, 24L, NativeCommandStreamEncoder.OP_DRAW_MULTI_INDEXED_EXT);
            stream.set(ValueLayout.JAVA_SHORT, 26L, (short) 0);
            stream.set(ValueLayout.JAVA_INT, 28L, 48); // 32 + align8(12)
            stream.set(ValueLayout.JAVA_INT, 32L, 1);
            stream.set(ValueLayout.JAVA_INT, 36L, 1);
            stream.set(ValueLayout.JAVA_INT, 40L, 0);
            stream.set(ValueLayout.JAVA_INT, 44L, 2); // invalid: must be 0 or 1
            stream.set(ValueLayout.JAVA_INT, 48L, 0);
            stream.set(ValueLayout.JAVA_INT, 52L, 0);
            assertEquals(NativeCommandStreamEncoder.ERR_INVALID_PACKET,
                    NativeFfmBridge.executeVkCmdStreamNonCritical(cb, dispatch, stream, 72));
            assertTrue(rec.log.isEmpty());
            assertThrows(IllegalStateException.class,
                    () -> NativeCommandStreamEncoder.validateStream(stream, 72));
        }
    }

    @Test
    void alternatingPushDescriptorAndDrawIndexedContrastingWorkloadBatchesWithMinimalFlushes() throws Throwable {
        // Adversarial contrasting workload: every single draw changes its UBO + sampler push descriptors
        // (historically caused a mid-pass flush + MemoryStack alloc + JNI transition on every draw).
        final long cbAddr = 0x40008000L;
        final int pairCount = 1000;
        try (MockVkRecorder rec = new MockVkRecorder();
             NativeCommandStreamEncoder enc = rec.createEncoder(NativeCommandStreamEncoder.DEFAULT_STREAM_CAPACITY_BYTES)) {

            for (int i = 0; i < pairCount; i++) {
                int pktOff = enc.beginPushDescriptorSetRaw(
                        null, cbAddr, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, 0x7777L, 0, 2);
                assertTrue(pktOff >= 0, "Push descriptor encode failed at pair " + i);
                enc.writePushDescriptorBuffer(pktOff, 0, 0,
                        VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, 0x1000L + i, (i & 7) * 256L, 256L);
                enc.writePushDescriptorImage(pktOff, 1, 1,
                        VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                        0x2000L + (i & 3), 0x3000L + i, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                enc.commitPushDescriptorSet(pktOff, 2);

                assertTrue(enc.encodeDrawIndexedRaw(null, cbAddr, 36 + (i & 15), 1, i * 6, 0, 0));
            }
            enc.flush();

            assertEquals(pairCount * 2, rec.log.size(),
                    "All 2,000 alternating push-descriptor + drawIndexed commands must execute");
            long flushes = VulkanFastPathConfig.STAT_CMD_STREAM_FLUSHES.get();
            assertTrue(flushes <= 5L,
                    "Expected <= 5 batched flushes for 2,000 commands across 32 KiB stream, got " + flushes);
            assertEquals(pairCount * 2L, VulkanFastPathConfig.STAT_CMD_STREAM_COMMANDS.get());

            // Verify exact interleaving at start, middle, and end
            assertTrue(rec.log.get(0).startsWith("PUSH_DS:cb=40008000,bp=0,layout=7777,set=0,writes=[b0:t6:buf=1000@0+256;"));
            assertEquals("DRAW_IDX:cb=40008000,36,1,0,0,0", rec.log.get(1));
            assertTrue(rec.log.get(1000).startsWith("PUSH_DS:cb=40008000,bp=0,layout=7777,set=0,writes=[b0:t6:buf=11f4@1024+256;"));
            assertEquals("DRAW_IDX:cb=40008000,40,1,3000,0,0", rec.log.get(1001));
            assertTrue(rec.log.get(1998).startsWith("PUSH_DS:cb=40008000,bp=0,layout=7777,set=0,writes=[b0:t6:buf=13e7@1792+256;"));
            assertEquals("DRAW_IDX:cb=40008000,43,1,5994,0,0", rec.log.get(1999));
        }
    }

    @Test
    void asyncPresentPropagatesWorkerThrowableSurfaceLostAndBoundedDrainTimeout() throws Exception {
        // 1. Worker Throwable is preserved and rethrown on render thread (not masked as DEVICE_LOST)
        AsyncPresentQueue throwingQueue = new AsyncPresentQueue(0x7F00_0003L, (sc, sem, idx) -> {
            throw new IllegalStateException("injected-present-boom");
        });
        try {
            assertEquals(VK10.VK_SUCCESS, throwingQueue.submitPresent(0x1L, 0x2L, 0));
            IllegalStateException ex = assertThrows(IllegalStateException.class, throwingQueue::drainAndConsumeStatus);
            assertEquals("injected-present-boom", ex.getMessage());
        } finally {
            throwingQueue.shutdown();
        }

        // 2. VK_ERROR_SURFACE_LOST_KHR sets suboptimalOrOutOfDate and surfaces cleanly
        AsyncPresentQueue lostSurfaceQueue = new AsyncPresentQueue(0x7F00_0004L,
                (sc, sem, idx) -> KHRSurface.VK_ERROR_SURFACE_LOST_KHR);
        try {
            assertEquals(VK10.VK_SUCCESS, lostSurfaceQueue.submitPresent(0x1L, 0x2L, 0));
            assertEquals(KHRSurface.VK_ERROR_SURFACE_LOST_KHR, lostSurfaceQueue.drainAndConsumeStatus());
            assertTrue(lostSurfaceQueue.isCurrentGenerationSuboptimalOrOutOfDate());
        } finally {
            lostSurfaceQueue.shutdown();
        }

        // 3. Bounded drain timeout prevents infinite hang on a stalled Wayland surface
        CountDownLatch releaseWorker = new CountDownLatch(1);
        CountDownLatch workerEntered = new CountDownLatch(1);
        AsyncPresentQueue stalledQueue = new AsyncPresentQueue(0x7F00_0005L, (sc, sem, idx) -> {
            workerEntered.countDown();
            try {
                releaseWorker.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            return VK10.VK_SUCCESS;
        }, 80L);
        try {
            assertEquals(VK10.VK_SUCCESS, stalledQueue.submitPresent(0x1L, 0x2L, 0));
            assertTrue(workerEntered.await(2, TimeUnit.SECONDS));
            assertFalse(stalledQueue.drain(), "drain() must time out cleanly instead of hanging forever");
            releaseWorker.countDown();
            assertTrue(stalledQueue.drain(), "drain() succeeds once stalled present unblocks");
        } finally {
            releaseWorker.countDown();
            stalledQueue.shutdown();
        }

        // 4. Multi-threaded M1 check: concurrent off-thread submits race registration/present/shutdown
        final long qHandle = 0x7F00_0006L;
        AtomicInteger concurrentOps = new AtomicInteger(0);
        AtomicInteger maxConcurrent = new AtomicInteger(0);
        AtomicBoolean stopHelper = new AtomicBoolean(false);
        Thread helperSubmitter = new Thread(() -> {
            while (!stopHelper.get()) {
                ReentrantLock lock = VulkanQueueSync.lockForQueue(qHandle);
                lock.lock();
                try {
                    int c = concurrentOps.incrementAndGet();
                    maxConcurrent.accumulateAndGet(c, Math::max);
                    concurrentOps.decrementAndGet();
                } finally {
                    lock.unlock();
                }
            }
        }, "Test-OffThread-Submitter");
        helperSubmitter.start();
        try {
            AsyncPresentQueue q = new AsyncPresentQueue(qHandle, (sc, sem, idx) -> {
                int c = concurrentOps.incrementAndGet();
                maxConcurrent.accumulateAndGet(c, Math::max);
                concurrentOps.decrementAndGet();
                return VK10.VK_SUCCESS;
            });
            try {
                for (int i = 0; i < 400; i++) {
                    assertEquals(VK10.VK_SUCCESS, q.submitPresent(0x200L, 0x300L, i & 3));
                }
                assertTrue(q.drain());
            } finally {
                q.shutdown();
            }
        } finally {
            stopHelper.set(true);
            helperSubmitter.join(2000L);
        }
        assertEquals(1, maxConcurrent.get(), "Unconditional VulkanQueueSync must never allow concurrent VkQueue ops");
    }
}
