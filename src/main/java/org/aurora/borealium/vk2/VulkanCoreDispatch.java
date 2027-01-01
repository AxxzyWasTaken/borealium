package org.aurora.borealium.vk2;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRDrawIndirectCount;
import org.lwjgl.vulkan.KHRDynamicRendering;
import org.lwjgl.vulkan.KHRDynamicRenderingLocalRead;
import org.lwjgl.vulkan.KHRPushDescriptor;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.KHRTimelineSemaphore;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VK14;
import org.lwjgl.vulkan.VKCapabilitiesDevice;
import org.lwjgl.vulkan.VkBufferMemoryBarrier;
import org.lwjgl.vulkan.VkBufferMemoryBarrier2;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkCommandBufferSubmitInfo;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkImageMemoryBarrier;
import org.lwjgl.vulkan.VkImageMemoryBarrier2;
import org.lwjgl.vulkan.VkMemoryBarrier;
import org.lwjgl.vulkan.VkMemoryBarrier2;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkRenderingAttachmentLocationInfo;
import org.lwjgl.vulkan.VkRenderingInfo;
import org.lwjgl.vulkan.VkRenderingInputAttachmentIndexInfo;
import org.lwjgl.vulkan.VkSemaphoreSignalInfo;
import org.lwjgl.vulkan.VkSemaphoreSubmitInfo;
import org.lwjgl.vulkan.VkSemaphoreWaitInfo;
import org.lwjgl.vulkan.VkSubmitInfo;
import org.lwjgl.vulkan.VkSubmitInfo2;
import org.lwjgl.vulkan.VkTimelineSemaphoreSubmitInfo;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Vulkan 1.0/1.2/1.3/1.4 core-first dispatch helper with guarded KHR extension and
 * Vulkan 1.0/1.2 legacy fallbacks.
 *
 * <p>On Vulkan 1.3/1.4 logical devices, drivers and RenderPearl may omit promoted KHR extension
 * names ({@code VK_KHR_synchronization2}, {@code VK_KHR_dynamic_rendering},
 * {@code VK_KHR_timeline_semaphore}, {@code VK_KHR_push_descriptor}), leaving KHR function
 * pointers {@code 0L}. Conversely, on Vulkan 1.2 logical devices without those extensions,
 * both the Vulkan 1.3/1.4 core pointers and KHR pointers may be {@code 0L}.
 *
 * <p>Every helper checks the core function pointer in {@link VKCapabilitiesDevice} first,
 * falls back to the KHR extension entry point when non-zero, and for synchronization/submit
 * commands falls back cleanly to Vulkan 1.0 {@code vkCmdPipelineBarrier} / {@code vkQueueSubmit}
 * instead of throwing {@link IllegalStateException}.
 */
public final class VulkanCoreDispatch {

    public enum DispatchPath {
        CORE,
        KHR,
        UNAVAILABLE
    }

    public enum BarrierDispatchPath {
        SYNC2_CORE,
        SYNC2_KHR,
        VK10_FALLBACK,
        UNAVAILABLE
    }

    private static final long STAGE2_TRANSFER_SUBBITS =
            0x0000_0001_0000_0000L // VK_PIPELINE_STAGE_2_COPY_BIT
            | 0x0000_0002_0000_0000L // VK_PIPELINE_STAGE_2_RESOLVE_BIT
            | 0x0000_0004_0000_0000L // VK_PIPELINE_STAGE_2_BLIT_BIT
            | 0x0000_0008_0000_0000L; // VK_PIPELINE_STAGE_2_CLEAR_BIT
    private static final long STAGE2_VERTEX_INPUT_SUBBITS =
            0x0000_0010_0000_0000L // VK_PIPELINE_STAGE_2_INDEX_INPUT_BIT
            | 0x0000_0020_0000_0000L; // VK_PIPELINE_STAGE_2_VERTEX_ATTRIBUTE_INPUT_BIT
    private static final long STAGE2_PRE_RASTER_BIT = 0x0000_0040_0000_0000L;
    private static final long STAGE2_KNOWN_MASK =
            0x0000_0000_7FFF_FFFFL
            | STAGE2_TRANSFER_SUBBITS
            | STAGE2_VERTEX_INPUT_SUBBITS
            | STAGE2_PRE_RASTER_BIT;

    private static final long ACCESS2_SHADER_READ_SUBBITS =
            0x0000_0001_0000_0000L // VK_ACCESS_2_SHADER_SAMPLED_READ_BIT
            | 0x0000_0002_0000_0000L; // VK_ACCESS_2_SHADER_STORAGE_READ_BIT
    private static final long ACCESS2_SHADER_WRITE_SUBBITS =
            0x0000_0004_0000_0000L; // VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT
    private static final long ACCESS2_KNOWN_MASK =
            0x0000_0000_7FFF_FFFFL
            | ACCESS2_SHADER_READ_SUBBITS
            | ACCESS2_SHADER_WRITE_SUBBITS;

    private VulkanCoreDispatch() {}

    public static DispatchPath selectPath(long coreFunctionAddress, long khrFunctionAddress) {
        if (coreFunctionAddress != 0L) {
            return DispatchPath.CORE;
        }
        if (khrFunctionAddress != 0L) {
            return DispatchPath.KHR;
        }
        return DispatchPath.UNAVAILABLE;
    }

    public static BarrierDispatchPath selectBarrierPath(
            long coreSync2Address,
            long khrSync2Address,
            long vk10BarrierAddress) {
        if (coreSync2Address != 0L) {
            return BarrierDispatchPath.SYNC2_CORE;
        }
        if (khrSync2Address != 0L) {
            return BarrierDispatchPath.SYNC2_KHR;
        }
        if (vk10BarrierAddress != 0L) {
            return BarrierDispatchPath.VK10_FALLBACK;
        }
        return BarrierDispatchPath.UNAVAILABLE;
    }

    /**
     * Translates a 64-bit Vulkan Synchronization2 {@code VkPipelineStageFlags2} mask into a valid
     * non-zero 32-bit Vulkan 1.0 {@code VkPipelineStageFlags} mask.
     */
    public static int translateStageMask2To1(long stage2, boolean isSrc) {
        if (stage2 == 0L) {
            return isSrc ? VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT : VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT;
        }
        int out = (int) (stage2 & 0x7FFF_FFFFL);
        if ((stage2 & STAGE2_TRANSFER_SUBBITS) != 0L) {
            out |= VK10.VK_PIPELINE_STAGE_TRANSFER_BIT;
        }
        if ((stage2 & STAGE2_VERTEX_INPUT_SUBBITS) != 0L) {
            out |= VK10.VK_PIPELINE_STAGE_VERTEX_INPUT_BIT;
        }
        if ((stage2 & STAGE2_PRE_RASTER_BIT) != 0L) {
            out |= VK10.VK_PIPELINE_STAGE_ALL_GRAPHICS_BIT;
        }
        if ((stage2 & ~STAGE2_KNOWN_MASK) != 0L) {
            out |= VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
        }
        if (out == 0) {
            return isSrc ? VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT : VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT;
        }
        return out;
    }

    /**
     * Translates a 64-bit Vulkan Synchronization2 {@code VkAccessFlags2} mask into a 32-bit
     * Vulkan 1.0 {@code VkAccessFlags} mask.
     */
    public static int translateAccessMask2To1(long access2) {
        if (access2 == 0L) {
            return 0;
        }
        int out = (int) (access2 & 0x7FFF_FFFFL);
        if ((access2 & ACCESS2_SHADER_READ_SUBBITS) != 0L) {
            out |= VK10.VK_ACCESS_SHADER_READ_BIT;
        }
        if ((access2 & ACCESS2_SHADER_WRITE_SUBBITS) != 0L) {
            out |= VK10.VK_ACCESS_SHADER_WRITE_BIT;
        }
        if ((access2 & ~ACCESS2_KNOWN_MASK) != 0L) {
            out |= VK10.VK_ACCESS_MEMORY_READ_BIT | VK10.VK_ACCESS_MEMORY_WRITE_BIT;
        }
        return out;
    }

    public static boolean hasSynchronization2(VkCommandBuffer commandBuffer) {
        if (commandBuffer == null) {
            return false;
        }
        return hasSynchronization2(commandBuffer.getCapabilities());
    }

    public static boolean hasSynchronization2(VkDevice device) {
        if (device == null) {
            return false;
        }
        return hasSynchronization2(device.getCapabilities());
    }

    public static boolean hasSynchronization2(VKCapabilitiesDevice caps) {
        return caps != null
                && selectPath(caps.vkCmdPipelineBarrier2, caps.vkCmdPipelineBarrier2KHR) != DispatchPath.UNAVAILABLE;
    }

    public static boolean hasDynamicRendering(VkCommandBuffer commandBuffer) {
        if (commandBuffer == null) {
            return false;
        }
        return hasDynamicRendering(commandBuffer.getCapabilities());
    }

    public static boolean hasDynamicRendering(VkDevice device) {
        if (device == null) {
            return false;
        }
        return hasDynamicRendering(device.getCapabilities());
    }

    public static boolean hasDynamicRendering(VKCapabilitiesDevice caps) {
        return caps != null
                && selectPath(caps.vkCmdBeginRendering, caps.vkCmdBeginRenderingKHR) != DispatchPath.UNAVAILABLE
                && selectPath(caps.vkCmdEndRendering, caps.vkCmdEndRenderingKHR) != DispatchPath.UNAVAILABLE;
    }

    public static boolean hasDynamicRenderingLocalRead(VkCommandBuffer commandBuffer) {
        if (commandBuffer == null) {
            return false;
        }
        return hasDynamicRenderingLocalRead(commandBuffer.getCapabilities());
    }

    public static boolean hasDynamicRenderingLocalRead(VkDevice device) {
        if (device == null) {
            return false;
        }
        return hasDynamicRenderingLocalRead(device.getCapabilities());
    }

    public static boolean hasDynamicRenderingLocalRead(VKCapabilitiesDevice caps) {
        return caps != null
                && hasDynamicRendering(caps)
                && selectPath(caps.vkCmdSetRenderingAttachmentLocations, caps.vkCmdSetRenderingAttachmentLocationsKHR)
                        != DispatchPath.UNAVAILABLE
                && selectPath(caps.vkCmdSetRenderingInputAttachmentIndices, caps.vkCmdSetRenderingInputAttachmentIndicesKHR)
                        != DispatchPath.UNAVAILABLE;
    }

    public static boolean hasQueueSubmit2(VkQueue queue) {
        if (queue == null) {
            return false;
        }
        VKCapabilitiesDevice caps = queue.getCapabilities();
        return caps != null
                && selectPath(caps.vkQueueSubmit2, caps.vkQueueSubmit2KHR) != DispatchPath.UNAVAILABLE;
    }

    public static boolean hasPushDescriptorSet(VkCommandBuffer commandBuffer) {
        if (commandBuffer == null) {
            return false;
        }
        return hasPushDescriptorSet(commandBuffer.getCapabilities());
    }

    public static boolean hasPushDescriptorSet(VKCapabilitiesDevice caps) {
        return caps != null
                && selectPath(caps.vkCmdPushDescriptorSet, caps.vkCmdPushDescriptorSetKHR) != DispatchPath.UNAVAILABLE;
    }

    public static boolean hasTimelineSemaphore(VkDevice device) {
        if (device == null) {
            return false;
        }
        return hasTimelineSemaphore(device.getCapabilities());
    }

    public static boolean hasTimelineSemaphore(VKCapabilitiesDevice caps) {
        return caps != null
                && selectPath(caps.vkGetSemaphoreCounterValue, caps.vkGetSemaphoreCounterValueKHR)
                        != DispatchPath.UNAVAILABLE;
    }

    public static boolean hasDrawIndirectCount(VkCommandBuffer commandBuffer) {
        if (commandBuffer == null) {
            return false;
        }
        return hasDrawIndirectCount(commandBuffer.getCapabilities());
    }

    public static boolean hasDrawIndirectCount(VkDevice device) {
        if (device == null) {
            return false;
        }
        return hasDrawIndirectCount(device.getCapabilities());
    }

    public static boolean hasDrawIndirectCount(VKCapabilitiesDevice caps) {
        return caps != null
                && selectPath(caps.vkCmdDrawIndexedIndirectCount, caps.vkCmdDrawIndexedIndirectCountKHR)
                        != DispatchPath.UNAVAILABLE;
    }

    public static void cmdDrawIndexedIndirectCount(
            VkCommandBuffer commandBuffer,
            long buffer,
            long offset,
            long countBuffer,
            long countBufferOffset,
            int maxDrawCount,
            int stride) {
        if (commandBuffer == null || buffer == 0L || countBuffer == 0L || maxDrawCount <= 0) {
            return;
        }
        VKCapabilitiesDevice caps = commandBuffer.getCapabilities();
        DispatchPath path = caps != null
                ? selectPath(caps.vkCmdDrawIndexedIndirectCount, caps.vkCmdDrawIndexedIndirectCountKHR)
                : DispatchPath.UNAVAILABLE;
        if (path == DispatchPath.CORE) {
            VK12.vkCmdDrawIndexedIndirectCount(
                    commandBuffer, buffer, offset, countBuffer, countBufferOffset, maxDrawCount, stride);
        } else if (path == DispatchPath.KHR) {
            KHRDrawIndirectCount.vkCmdDrawIndexedIndirectCountKHR(
                    commandBuffer, buffer, offset, countBuffer, countBufferOffset, maxDrawCount, stride);
        }
    }

    public static void cmdPipelineBarrier2(VkCommandBuffer commandBuffer, VkDependencyInfo dependencyInfo) {
        if (commandBuffer == null || dependencyInfo == null) {
            return;
        }
        VKCapabilitiesDevice caps = commandBuffer.getCapabilities();
        BarrierDispatchPath path = caps != null
                ? selectBarrierPath(caps.vkCmdPipelineBarrier2, caps.vkCmdPipelineBarrier2KHR, caps.vkCmdPipelineBarrier)
                : BarrierDispatchPath.UNAVAILABLE;
        if (path == BarrierDispatchPath.SYNC2_CORE) {
            VK13.vkCmdPipelineBarrier2(commandBuffer, dependencyInfo);
        } else if (path == BarrierDispatchPath.SYNC2_KHR) {
            KHRSynchronization2.vkCmdPipelineBarrier2KHR(commandBuffer, dependencyInfo);
        } else if (path == BarrierDispatchPath.VK10_FALLBACK) {
            emitVk10PipelineBarrierFallback(commandBuffer, dependencyInfo);
        }
    }

    private static void emitVk10PipelineBarrierFallback(
            VkCommandBuffer commandBuffer,
            VkDependencyInfo dependencyInfo) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            int srcStageMask = 0;
            int dstStageMask = 0;

            VkMemoryBarrier2.Buffer srcMem = dependencyInfo.pMemoryBarriers();
            VkMemoryBarrier.Buffer dstMem = null;
            if (srcMem != null && srcMem.remaining() > 0) {
                int count = srcMem.remaining();
                int basePos = srcMem.position();
                dstMem = VkMemoryBarrier.calloc(count, stack);
                for (int i = 0; i < count; i++) {
                    VkMemoryBarrier2 b2 = srcMem.get(basePos + i);
                    srcStageMask |= translateStageMask2To1(b2.srcStageMask(), true);
                    dstStageMask |= translateStageMask2To1(b2.dstStageMask(), false);
                    dstMem.get(i)
                            .sType$Default()
                            .srcAccessMask(translateAccessMask2To1(b2.srcAccessMask()))
                            .dstAccessMask(translateAccessMask2To1(b2.dstAccessMask()));
                }
            }

            VkBufferMemoryBarrier2.Buffer srcBuf = dependencyInfo.pBufferMemoryBarriers();
            VkBufferMemoryBarrier.Buffer dstBuf = null;
            if (srcBuf != null && srcBuf.remaining() > 0) {
                int count = srcBuf.remaining();
                int basePos = srcBuf.position();
                dstBuf = VkBufferMemoryBarrier.calloc(count, stack);
                for (int i = 0; i < count; i++) {
                    VkBufferMemoryBarrier2 b2 = srcBuf.get(basePos + i);
                    srcStageMask |= translateStageMask2To1(b2.srcStageMask(), true);
                    dstStageMask |= translateStageMask2To1(b2.dstStageMask(), false);
                    dstBuf.get(i)
                            .sType$Default()
                            .srcAccessMask(translateAccessMask2To1(b2.srcAccessMask()))
                            .dstAccessMask(translateAccessMask2To1(b2.dstAccessMask()))
                            .srcQueueFamilyIndex(b2.srcQueueFamilyIndex())
                            .dstQueueFamilyIndex(b2.dstQueueFamilyIndex())
                            .buffer(b2.buffer())
                            .offset(b2.offset())
                            .size(b2.size());
                }
            }

            VkImageMemoryBarrier2.Buffer srcImg = dependencyInfo.pImageMemoryBarriers();
            VkImageMemoryBarrier.Buffer dstImg = null;
            if (srcImg != null && srcImg.remaining() > 0) {
                int count = srcImg.remaining();
                int basePos = srcImg.position();
                dstImg = VkImageMemoryBarrier.calloc(count, stack);
                for (int i = 0; i < count; i++) {
                    VkImageMemoryBarrier2 b2 = srcImg.get(basePos + i);
                    srcStageMask |= translateStageMask2To1(b2.srcStageMask(), true);
                    dstStageMask |= translateStageMask2To1(b2.dstStageMask(), false);
                    VkImageMemoryBarrier out = dstImg.get(i)
                            .sType$Default()
                            .srcAccessMask(translateAccessMask2To1(b2.srcAccessMask()))
                            .dstAccessMask(translateAccessMask2To1(b2.dstAccessMask()))
                            .oldLayout(b2.oldLayout())
                            .newLayout(b2.newLayout())
                            .srcQueueFamilyIndex(b2.srcQueueFamilyIndex())
                            .dstQueueFamilyIndex(b2.dstQueueFamilyIndex())
                            .image(b2.image());
                    out.subresourceRange().set(b2.subresourceRange());
                }
            }

            if (srcStageMask == 0) {
                srcStageMask = VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT;
            }
            if (dstStageMask == 0) {
                dstStageMask = VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT;
            }
            VK10.vkCmdPipelineBarrier(
                    commandBuffer,
                    srcStageMask,
                    dstStageMask,
                    dependencyInfo.dependencyFlags(),
                    dstMem,
                    dstBuf,
                    dstImg);
        }
    }

    public static void cmdBeginRendering(VkCommandBuffer commandBuffer, VkRenderingInfo renderingInfo) {
        if (commandBuffer == null || renderingInfo == null) {
            return;
        }
        VKCapabilitiesDevice caps = commandBuffer.getCapabilities();
        DispatchPath path = caps != null
                ? selectPath(caps.vkCmdBeginRendering, caps.vkCmdBeginRenderingKHR)
                : DispatchPath.UNAVAILABLE;
        if (path == DispatchPath.CORE) {
            VK13.vkCmdBeginRendering(commandBuffer, renderingInfo);
        } else if (path == DispatchPath.KHR) {
            KHRDynamicRendering.vkCmdBeginRenderingKHR(commandBuffer, renderingInfo);
        }
    }

    public static void cmdEndRendering(VkCommandBuffer commandBuffer) {
        if (commandBuffer == null) {
            return;
        }
        VKCapabilitiesDevice caps = commandBuffer.getCapabilities();
        DispatchPath path = caps != null
                ? selectPath(caps.vkCmdEndRendering, caps.vkCmdEndRenderingKHR)
                : DispatchPath.UNAVAILABLE;
        if (path == DispatchPath.CORE) {
            VK13.vkCmdEndRendering(commandBuffer);
        } else if (path == DispatchPath.KHR) {
            KHRDynamicRendering.vkCmdEndRenderingKHR(commandBuffer);
        }
    }

    public static void cmdSetRenderingAttachmentLocations(
            VkCommandBuffer commandBuffer,
            VkRenderingAttachmentLocationInfo locationInfo) {
        if (commandBuffer == null || locationInfo == null) {
            return;
        }
        VKCapabilitiesDevice caps = commandBuffer.getCapabilities();
        DispatchPath path = caps != null
                ? selectPath(caps.vkCmdSetRenderingAttachmentLocations, caps.vkCmdSetRenderingAttachmentLocationsKHR)
                : DispatchPath.UNAVAILABLE;
        if (path == DispatchPath.CORE) {
            VK14.vkCmdSetRenderingAttachmentLocations(commandBuffer, locationInfo);
        } else if (path == DispatchPath.KHR) {
            KHRDynamicRenderingLocalRead.vkCmdSetRenderingAttachmentLocationsKHR(commandBuffer, locationInfo);
        }
    }

    public static void cmdSetRenderingInputAttachmentIndices(
            VkCommandBuffer commandBuffer,
            VkRenderingInputAttachmentIndexInfo indexInfo) {
        if (commandBuffer == null || indexInfo == null) {
            return;
        }
        VKCapabilitiesDevice caps = commandBuffer.getCapabilities();
        DispatchPath path = caps != null
                ? selectPath(caps.vkCmdSetRenderingInputAttachmentIndices, caps.vkCmdSetRenderingInputAttachmentIndicesKHR)
                : DispatchPath.UNAVAILABLE;
        if (path == DispatchPath.CORE) {
            VK14.vkCmdSetRenderingInputAttachmentIndices(commandBuffer, indexInfo);
        } else if (path == DispatchPath.KHR) {
            KHRDynamicRenderingLocalRead.vkCmdSetRenderingInputAttachmentIndicesKHR(commandBuffer, indexInfo);
        }
    }

    public static int queueSubmit2(VkQueue queue, VkSubmitInfo2.Buffer submits, long fence) {
        if (queue == null) {
            return VK10.VK_ERROR_INITIALIZATION_FAILED;
        }
        if (!VulkanQueueSync.requiresQueueExternalSync()) {
            return queueSubmit2Unlocked(queue, submits, fence);
        }
        ReentrantLock lock = VulkanQueueSync.lockForQueue(queue.address());
        lock.lock();
        try {
            return queueSubmit2Unlocked(queue, submits, fence);
        } finally {
            lock.unlock();
        }
    }

    private static int queueSubmit2Unlocked(VkQueue queue, VkSubmitInfo2.Buffer submits, long fence) {
        VKCapabilitiesDevice caps = queue.getCapabilities();
        BarrierDispatchPath path = caps != null
                ? selectBarrierPath(caps.vkQueueSubmit2, caps.vkQueueSubmit2KHR, caps.vkQueueSubmit)
                : BarrierDispatchPath.UNAVAILABLE;
        if (path == BarrierDispatchPath.SYNC2_CORE) {
            return VK13.vkQueueSubmit2(queue, submits, fence);
        } else if (path == BarrierDispatchPath.SYNC2_KHR) {
            return KHRSynchronization2.vkQueueSubmit2KHR(queue, submits, fence);
        } else if (path == BarrierDispatchPath.VK10_FALLBACK) {
            return emitVk10QueueSubmitFallback(queue, submits, fence);
        }
        return VK10.VK_ERROR_FEATURE_NOT_PRESENT;
    }

    private static int emitVk10QueueSubmitFallback(
            VkQueue queue,
            VkSubmitInfo2.Buffer submits,
            long fence) {
        if (submits == null || submits.remaining() == 0) {
            return VK10.vkQueueSubmit(queue, (VkSubmitInfo.Buffer) null, fence);
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            int count = submits.remaining();
            int basePos = submits.position();
            VkSubmitInfo.Buffer legacy = VkSubmitInfo.calloc(count, stack);
            for (int i = 0; i < count; i++) {
                VkSubmitInfo2 s2 = submits.get(basePos + i);
                VkSubmitInfo s1 = legacy.get(i).sType$Default();

                boolean hasTimelineValues = false;
                LongBuffer waitVals = null;
                LongBuffer signalVals = null;

                VkSemaphoreSubmitInfo.Buffer waits = s2.pWaitSemaphoreInfos();
                if (waits != null && waits.remaining() > 0) {
                    int wc = waits.remaining();
                    int wBase = waits.position();
                    LongBuffer waitSems = stack.mallocLong(wc);
                    IntBuffer waitStages = stack.mallocInt(wc);
                    waitVals = stack.mallocLong(wc);
                    for (int w = 0; w < wc; w++) {
                        VkSemaphoreSubmitInfo wi = waits.get(wBase + w);
                        waitSems.put(w, wi.semaphore());
                        waitStages.put(w, translateStageMask2To1(wi.stageMask(), false));
                        long val = wi.value();
                        waitVals.put(w, val);
                        if (val != 0L) {
                            hasTimelineValues = true;
                        }
                    }
                    s1.waitSemaphoreCount(wc);
                    s1.pWaitSemaphores(waitSems);
                    s1.pWaitDstStageMask(waitStages);
                }

                VkCommandBufferSubmitInfo.Buffer cbs = s2.pCommandBufferInfos();
                if (cbs != null && cbs.remaining() > 0) {
                    int cc = cbs.remaining();
                    int cBase = cbs.position();
                    PointerBuffer cbPtrs = stack.mallocPointer(cc);
                    for (int c = 0; c < cc; c++) {
                        cbPtrs.put(c, cbs.get(cBase + c).commandBuffer());
                    }
                    s1.pCommandBuffers(cbPtrs);
                }

                VkSemaphoreSubmitInfo.Buffer signals = s2.pSignalSemaphoreInfos();
                if (signals != null && signals.remaining() > 0) {
                    int sc = signals.remaining();
                    int sBase = signals.position();
                    LongBuffer sigSems = stack.mallocLong(sc);
                    signalVals = stack.mallocLong(sc);
                    for (int s = 0; s < sc; s++) {
                        VkSemaphoreSubmitInfo si = signals.get(sBase + s);
                        sigSems.put(s, si.semaphore());
                        long val = si.value();
                        signalVals.put(s, val);
                        if (val != 0L) {
                            hasTimelineValues = true;
                        }
                    }
                    s1.pSignalSemaphores(sigSems);
                }

                if (hasTimelineValues) {
                    VkTimelineSemaphoreSubmitInfo timeline =
                            VkTimelineSemaphoreSubmitInfo.calloc(stack).sType$Default();
                    if (waitVals != null) {
                        timeline.pWaitSemaphoreValues(waitVals);
                    }
                    if (signalVals != null) {
                        timeline.pSignalSemaphoreValues(signalVals);
                    }
                    s1.pNext(timeline.address());
                }
            }
            return VK10.vkQueueSubmit(queue, legacy, fence);
        }
    }

    public static void cmdPushDescriptorSet(
            VkCommandBuffer commandBuffer,
            int pipelineBindPoint,
            long layout,
            int set,
            VkWriteDescriptorSet.Buffer descriptorWrites) {
        if (commandBuffer == null || descriptorWrites == null) {
            return;
        }
        VKCapabilitiesDevice caps = commandBuffer.getCapabilities();
        DispatchPath path = caps != null
                ? selectPath(caps.vkCmdPushDescriptorSet, caps.vkCmdPushDescriptorSetKHR)
                : DispatchPath.UNAVAILABLE;
        if (path == DispatchPath.CORE) {
            VK14.vkCmdPushDescriptorSet(commandBuffer, pipelineBindPoint, layout, set, descriptorWrites);
        } else if (path == DispatchPath.KHR) {
            KHRPushDescriptor.vkCmdPushDescriptorSetKHR(commandBuffer, pipelineBindPoint, layout, set, descriptorWrites);
        }
    }

    public static int getSemaphoreCounterValue(VkDevice device, long semaphore, LongBuffer pValue) {
        if (device == null || pValue == null) {
            return VK10.VK_ERROR_INITIALIZATION_FAILED;
        }
        VKCapabilitiesDevice caps = device.getCapabilities();
        DispatchPath path = caps != null
                ? selectPath(caps.vkGetSemaphoreCounterValue, caps.vkGetSemaphoreCounterValueKHR)
                : DispatchPath.UNAVAILABLE;
        if (path == DispatchPath.CORE) {
            return VK12.vkGetSemaphoreCounterValue(device, semaphore, pValue);
        } else if (path == DispatchPath.KHR) {
            return KHRTimelineSemaphore.vkGetSemaphoreCounterValueKHR(device, semaphore, pValue);
        }
        return VK10.VK_ERROR_FEATURE_NOT_PRESENT;
    }

    public static int waitSemaphores(VkDevice device, VkSemaphoreWaitInfo waitInfo, long timeout) {
        if (device == null || waitInfo == null) {
            return VK10.VK_ERROR_INITIALIZATION_FAILED;
        }
        VKCapabilitiesDevice caps = device.getCapabilities();
        DispatchPath path = caps != null
                ? selectPath(caps.vkWaitSemaphores, caps.vkWaitSemaphoresKHR)
                : DispatchPath.UNAVAILABLE;
        if (path == DispatchPath.CORE) {
            return VK12.vkWaitSemaphores(device, waitInfo, timeout);
        } else if (path == DispatchPath.KHR) {
            return KHRTimelineSemaphore.vkWaitSemaphoresKHR(device, waitInfo, timeout);
        }
        return VK10.VK_ERROR_FEATURE_NOT_PRESENT;
    }

    public static int signalSemaphore(VkDevice device, VkSemaphoreSignalInfo signalInfo) {
        if (device == null || signalInfo == null) {
            return VK10.VK_ERROR_INITIALIZATION_FAILED;
        }
        VKCapabilitiesDevice caps = device.getCapabilities();
        DispatchPath path = caps != null
                ? selectPath(caps.vkSignalSemaphore, caps.vkSignalSemaphoreKHR)
                : DispatchPath.UNAVAILABLE;
        if (path == DispatchPath.CORE) {
            return VK12.vkSignalSemaphore(device, signalInfo);
        } else if (path == DispatchPath.KHR) {
            return KHRTimelineSemaphore.vkSignalSemaphoreKHR(device, signalInfo);
        }
        return VK10.VK_ERROR_FEATURE_NOT_PRESENT;
    }
}
