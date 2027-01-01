package org.aurora.borealium.vk2;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSampler;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import com.mojang.renderpearl.util.TextureViewAndSampler;
import it.unimi.dsi.fastutil.objects.ReferenceList;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.KHRPushDescriptor;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VK14;
import org.lwjgl.vulkan.VKCapabilitiesDevice;
import org.lwjgl.vulkan.VkBufferViewCreateInfo;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import java.nio.LongBuffer;
import java.util.List;

/**
 * Zero-allocation off-heap {@code vkCmdPushDescriptorSet} writer with cross-pass
 * {@link CommandBufferStateCache} dirty-mask diffing and Vulkan 1.4 core-first dispatch.
 *
 * <p>Replaces RenderPearl's per-binding {@code VkWriteDescriptorSet.Buffer} /
 * {@code VkDescriptorBufferInfo.Buffer} / {@code VkDescriptorImageInfo.Buffer} LWJGL wrapper
 * allocations with raw {@code MemoryStack.ncalloc} + {@code MemoryUtil.memPut*} writes,
 * pushes ONLY bindings that differ from what is already bound on the active
 * {@code VkCommandBuffer} (or skips the call completely when unchanged across draws or
 * consecutive render passes), and guards against closed texture/sampler views.</p>
 *
 * <p>Supports {@code UNIFORM_BUFFER}, {@code COMBINED_IMAGE_SAMPLER}, and (when
 * {@code -Dborealium.fastPushTexelBuffers} is enabled and {@link TexelBufferViewCache} owns
 * the view cache) persistent {@code UNIFORM_TEXEL_BUFFER} bindings such as Sodium's
 * {@code u_SectionTimeInfo}. Any uncached/transient texel buffer ({@code bufferView == 0L}),
 * {@code sgvulkanite} takeover, {@code null} value, or &gt;64 bindings falls back cleanly to
 * RenderPearl's vanilla {@code pushDescriptors()}.</p>
 */
public final class FastPushDescriptorWriter {
    public static final String FAST_PUSH_TEXEL_BUFFERS_SYSPROP =
            VulkanFastPathConfig.FAST_PUSH_TEXEL_BUFFERS_SYSPROP;

    public static final int RESULT_FALLBACK = 0;
    public static final int RESULT_SKIPPED_UNCHANGED = 1;
    public static final int RESULT_PUSHED = 2;
    public static final int RESULT_CLOSED_RESOURCE = 3;

    private FastPushDescriptorWriter() {
    }

    /**
     * Resolves or creates a cached {@code VkBufferView} for a persistent direct texel buffer slice
     * (such as Sodium's {@code u_SectionTimeInfo}). Returns {@code 0L} whenever fast texel pushes
     * are disabled, {@code sgvulkanite} owns the view cache, the buffer is not a persistent direct
     * buffer, or {@code vkCreateBufferView} fails — signalling callers to fall back to vanilla.
     */
    public static long resolveTexelBufferView(
            VulkanDevice device,
            VulkanCommandEncoder encoder,
            BindGroupLayout.UniformDescription desc,
            GpuBufferSlice slice,
            VulkanGpuBuffer vkBuf) {
        if (!VulkanFastPathConfig.isFastPushTexelBuffersEnabled()
                || !(device instanceof VulkanDeviceVk2Access devAccess)
                || encoder == null
                || desc == null
                || desc.gpuFormat() == null
                || slice == null
                || vkBuf == null) {
            return 0L;
        }
        long range = slice.length();
        if (range <= 0L) {
            return 0L;
        }
        long bufHandle = DirectUmaUploads.resolveVkBuffer(vkBuf);
        if (bufHandle == 0L || !DirectUmaUploads.isPersistentDirectVkBuffer(vkBuf, bufHandle)) {
            return 0L;
        }
        long offset = DirectUmaUploads.resolveOffset(vkBuf, slice.offset());
        int vkFormat = VulkanConst.toVk(desc.gpuFormat());
        TexelBufferViewCache cache = devAccess.vk2$bufferViewCache();
        if (cache == null) {
            return 0L;
        }
        long cached = cache.get(bufHandle, offset, range, vkFormat);
        if (cached != 0L) {
            return cached;
        }
        VkDevice vkDevice = device.vkDevice();
        if (vkDevice == null) {
            return 0L;
        }
        return cache.getOrCreate(
                bufHandle,
                offset,
                range,
                vkFormat,
                (b, off, len, fmt) -> createBufferView(vkDevice, b, off, len, fmt),
                evicted -> encoder.queueForDestroy(() -> VK10.vkDestroyBufferView(vkDevice, evicted, null)));
    }

    private static long createBufferView(
            VkDevice vkDevice,
            long vkBuffer,
            long offset,
            long range,
            int vkFormat) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferViewCreateInfo createInfo = VkBufferViewCreateInfo.calloc(stack)
                    .sType$Default()
                    .buffer(vkBuffer)
                    .offset(offset)
                    .range(range)
                    .format(vkFormat);
            LongBuffer pView = stack.mallocLong(1);
            int res = VK12.vkCreateBufferView(vkDevice, createInfo, null, pView);
            return res == VK12.VK_SUCCESS ? pView.get(0) : 0L;
        }
    }

    public static int tryPush(
            VkCommandBuffer cb,
            long pipelineLayout,
            List<BindGroupLayout.UniformDescription> descList,
            ReferenceList<Object> uniforms,
            CommandBufferStateCache stateCache,
            VulkanCommandEncoderVk2Access encoderAccess) {
        return tryPush(cb, pipelineLayout, descList, uniforms, stateCache, encoderAccess, null, null);
    }

    public static int tryPush(
            VkCommandBuffer cb,
            long pipelineLayout,
            List<BindGroupLayout.UniformDescription> descList,
            ReferenceList<Object> uniforms,
            CommandBufferStateCache stateCache,
            VulkanCommandEncoderVk2Access encoderAccess,
            VulkanDevice device,
            VulkanCommandEncoder encoder) {
        return tryPush(cb, pipelineLayout, 0L, descList, uniforms, stateCache, encoderAccess, device, encoder);
    }

    public static int tryPush(
            VkCommandBuffer cb,
            long pipelineLayout,
            long layoutCompatKey,
            List<BindGroupLayout.UniformDescription> descList,
            ReferenceList<Object> uniforms,
            CommandBufferStateCache stateCache,
            VulkanCommandEncoderVk2Access encoderAccess,
            VulkanDevice device,
            VulkanCommandEncoder encoder) {
        if (cb == null || pipelineLayout == 0L || descList == null || uniforms == null) {
            return RESULT_FALLBACK;
        }
        int count = descList.size();
        if (count == 0) {
            return RESULT_SKIPPED_UNCHANGED;
        }
        if (count > CommandBufferStateCache.MAX_DESCRIPTOR_BINDINGS || count > uniforms.size()) {
            if (stateCache != null) {
                stateCache.invalidateDescriptors();
            }
            return RESULT_FALLBACK;
        }

        VKCapabilitiesDevice caps = cb.getCapabilities();
        if (caps == null) {
            return RESULT_FALLBACK;
        }
        boolean useCore = caps.vkCmdPushDescriptorSet != 0L;
        if (!useCore && caps.vkCmdPushDescriptorSetKHR == 0L) {
            return RESULT_FALLBACK;
        }

        boolean useStateCache = stateCache != null && VulkanFastPathConfig.isCrossPassStateCacheEnabled();
        if (useStateCache) {
            stateCache.prepareDescriptorDiff(cb.address(), pipelineLayout, layoutCompatKey);
        }
        long submitIdx = encoderAccess != null ? encoderAccess.vk2$currentSubmitIndex() : 0L;

        long changedMask = 0L;
        int bufWriteCount = 0;
        int imgWriteCount = 0;
        int texelWriteCount = 0;
        int firstTexelIdx = -1;
        long firstTexelView = 0L;
        long[] extraTexelViews = null;

        for (int i = 0; i < count; i++) {
            BindGroupLayout.UniformDescription desc = descList.get(i);
            Object val = uniforms.get(i);
            if (desc == null || val == null) {
                if (stateCache != null) {
                    stateCache.invalidateDescriptors();
                }
                return RESULT_FALLBACK;
            }
            UniformType type = desc.type();
            if (type == UniformType.UNIFORM_BUFFER) {
                if (!(val instanceof GpuBufferSlice slice)
                        || !(slice.buffer() instanceof VulkanGpuBuffer vkBuf)) {
                    if (stateCache != null) {
                        stateCache.invalidateDescriptors();
                    }
                    return RESULT_FALLBACK;
                }
                long bufHandle = DirectUmaUploads.resolveVkBuffer(vkBuf);
                long offset = DirectUmaUploads.resolveOffset(vkBuf, slice.offset());
                long range = slice.length();
                DirectUmaUploads.markBound(vkBuf, submitIdx);
                if (!useStateCache || stateCache.isUniformBufferChanged(i, bufHandle, offset, range)) {
                    changedMask |= (1L << i);
                    bufWriteCount++;
                }
            } else if (type == UniformType.COMBINED_IMAGE_SAMPLER) {
                if (!(val instanceof TextureViewAndSampler tvs)
                        || !(tvs.view() instanceof VulkanGpuTextureView vkView)
                        || !(tvs.sampler() instanceof VulkanGpuSampler vkSampler)) {
                    if (stateCache != null) {
                        stateCache.invalidateDescriptors();
                    }
                    return RESULT_FALLBACK;
                }
                VulkanGpuTexture vkTex = vkView.texture();
                if (vkView.isClosed() || vkSampler.isClosed() || vkTex == null || vkTex.isClosed()) {
                    return RESULT_CLOSED_RESOURCE;
                }
                long samplerHandle = vkSampler.vkSampler();
                long viewHandle = vkView.vkImageView();
                if (!useStateCache || stateCache.isSamplerChanged(
                        i, samplerHandle, viewHandle, VK10.VK_IMAGE_LAYOUT_GENERAL)) {
                    changedMask |= (1L << i);
                    imgWriteCount++;
                }
            } else if (type == UniformType.TEXEL_BUFFER) {
                if (!VulkanFastPathConfig.isFastPushTexelBuffersEnabled()
                        || !(val instanceof GpuBufferSlice slice)
                        || !(slice.buffer() instanceof VulkanGpuBuffer vkBuf)) {
                    if (stateCache != null) {
                        stateCache.invalidateDescriptors();
                    }
                    return RESULT_FALLBACK;
                }
                DirectUmaUploads.markBound(vkBuf, submitIdx);
                long viewHandle = resolveTexelBufferView(device, encoder, desc, slice, vkBuf);
                if (viewHandle == 0L) {
                    if (stateCache != null) {
                        stateCache.invalidateDescriptors();
                    }
                    return RESULT_FALLBACK;
                }
                if (firstTexelIdx < 0) {
                    firstTexelIdx = i;
                    firstTexelView = viewHandle;
                } else {
                    if (extraTexelViews == null) {
                        extraTexelViews = new long[count];
                        extraTexelViews[firstTexelIdx] = firstTexelView;
                    }
                    extraTexelViews[i] = viewHandle;
                }
                if (!useStateCache || stateCache.isTexelBufferChanged(i, viewHandle)) {
                    changedMask |= (1L << i);
                    texelWriteCount++;
                }
            } else {
                if (stateCache != null) {
                    stateCache.invalidateDescriptors();
                }
                return RESULT_FALLBACK;
            }
        }

        if (changedMask == 0L) {
            if (VulkanFastPathConfig.statsEnabled) {
                VulkanFastPathConfig.STAT_DESCRIPTOR_PUSHES_ELIDED.incrementAndGet();
            }
            return RESULT_SKIPPED_UNCHANGED;
        }

        int writeCount = bufWriteCount + imgWriteCount + texelWriteCount;

        // Zero-flush ABI v2 native command-stream fast path: encodes only dirty bindings directly
        // into the off-heap command stream (opcode 13) with zero stream flush and zero MemoryStack
        // allocation, preserving full batching across draws and render passes.
        NativeCommandStreamEncoder stream = encoderAccess != null ? encoderAccess.vk2$commandStream() : null;
        if (stream != null && stream.isActive() && stream.hasPushDescriptorSetSupport()
                && writeCount <= NativeCommandStreamEncoder.MAX_PUSH_DESCRIPTORS) {
            int pktOff = stream.beginPushDescriptorSet(
                    cb,
                    VK10.VK_PIPELINE_BIND_POINT_GRAPHICS,
                    pipelineLayout,
                    0,
                    writeCount);
            if (pktOff >= 0) {
                int writeIdx = 0;
                long mask = changedMask;
                while (mask != 0L) {
                    int i = Long.numberOfTrailingZeros(mask);
                    mask &= mask - 1L;

                    BindGroupLayout.UniformDescription desc = descList.get(i);
                    Object val = uniforms.get(i);
                    UniformType type = desc.type();
                    if (type == UniformType.UNIFORM_BUFFER) {
                        GpuBufferSlice slice = (GpuBufferSlice) val;
                        VulkanGpuBuffer vkBuf = (VulkanGpuBuffer) slice.buffer();
                        long bufHandle = DirectUmaUploads.resolveVkBuffer(vkBuf);
                        long offset = DirectUmaUploads.resolveOffset(vkBuf, slice.offset());
                        long range = slice.length();
                        stream.writePushDescriptorBuffer(
                                pktOff,
                                writeIdx++,
                                i,
                                VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,
                                bufHandle,
                                offset,
                                range);
                        if (useStateCache) {
                            stateCache.recordUniformBuffer(i, bufHandle, offset, range);
                        }
                    } else if (type == UniformType.COMBINED_IMAGE_SAMPLER) {
                        TextureViewAndSampler tvs = (TextureViewAndSampler) val;
                        long samplerHandle = ((VulkanGpuSampler) tvs.sampler()).vkSampler();
                        long viewHandle = ((VulkanGpuTextureView) tvs.view()).vkImageView();
                        stream.writePushDescriptorImage(
                                pktOff,
                                writeIdx++,
                                i,
                                VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                                samplerHandle,
                                viewHandle,
                                VK10.VK_IMAGE_LAYOUT_GENERAL);
                        if (useStateCache) {
                            stateCache.recordSampler(i, samplerHandle, viewHandle, VK10.VK_IMAGE_LAYOUT_GENERAL);
                        }
                    } else {
                        long viewHandle = extraTexelViews != null ? extraTexelViews[i] : firstTexelView;
                        stream.writePushDescriptorTexelBuffer(
                                pktOff,
                                writeIdx++,
                                i,
                                VK10.VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER,
                                viewHandle);
                        if (useStateCache) {
                            stateCache.recordTexelBuffer(i, viewHandle);
                        }
                    }
                }
                stream.commitPushDescriptorSet(pktOff, writeCount);
                if (VulkanFastPathConfig.statsEnabled) {
                    VulkanFastPathConfig.STAT_FAST_DESCRIPTOR_PUSHES.incrementAndGet();
                }
                return RESULT_PUSHED;
            }
        }

        if (encoderAccess != null) {
            encoderAccess.vk2$flushCommandStream();
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            long writesAddr = stack.ncalloc(VkWriteDescriptorSet.ALIGNOF, writeCount, VkWriteDescriptorSet.SIZEOF);
            long bufInfosAddr = bufWriteCount > 0
                    ? stack.nmalloc(VkDescriptorBufferInfo.ALIGNOF, bufWriteCount * VkDescriptorBufferInfo.SIZEOF)
                    : 0L;
            long imgInfosAddr = imgWriteCount > 0
                    ? stack.nmalloc(VkDescriptorImageInfo.ALIGNOF, imgWriteCount * VkDescriptorImageInfo.SIZEOF)
                    : 0L;
            long texelViewsAddr = texelWriteCount > 0
                    ? stack.nmalloc(Long.BYTES, texelWriteCount * Long.BYTES)
                    : 0L;

            long curWrite = writesAddr;
            long curBufInfo = bufInfosAddr;
            long curImgInfo = imgInfosAddr;
            long curTexelView = texelViewsAddr;

            long mask = changedMask;
            while (mask != 0L) {
                int i = Long.numberOfTrailingZeros(mask);
                mask &= mask - 1L;

                BindGroupLayout.UniformDescription desc = descList.get(i);
                Object val = uniforms.get(i);
                UniformType type = desc.type();

                MemoryUtil.memPutInt(curWrite + VkWriteDescriptorSet.STYPE, VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET);
                MemoryUtil.memPutInt(curWrite + VkWriteDescriptorSet.DSTBINDING, i);
                MemoryUtil.memPutInt(curWrite + VkWriteDescriptorSet.DESCRIPTORCOUNT, 1);

                if (type == UniformType.UNIFORM_BUFFER) {
                    GpuBufferSlice slice = (GpuBufferSlice) val;
                    VulkanGpuBuffer vkBuf = (VulkanGpuBuffer) slice.buffer();
                    long bufHandle = DirectUmaUploads.resolveVkBuffer(vkBuf);
                    long offset = DirectUmaUploads.resolveOffset(vkBuf, slice.offset());
                    long range = slice.length();

                    MemoryUtil.memPutLong(curBufInfo + VkDescriptorBufferInfo.BUFFER, bufHandle);
                    MemoryUtil.memPutLong(curBufInfo + VkDescriptorBufferInfo.OFFSET, offset);
                    MemoryUtil.memPutLong(curBufInfo + VkDescriptorBufferInfo.RANGE, range);

                    MemoryUtil.memPutInt(curWrite + VkWriteDescriptorSet.DESCRIPTORTYPE, VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER);
                    MemoryUtil.memPutAddress(curWrite + VkWriteDescriptorSet.PBUFFERINFO, curBufInfo);

                    if (useStateCache) {
                        stateCache.recordUniformBuffer(i, bufHandle, offset, range);
                    }
                    curBufInfo += VkDescriptorBufferInfo.SIZEOF;
                } else if (type == UniformType.COMBINED_IMAGE_SAMPLER) {
                    TextureViewAndSampler tvs = (TextureViewAndSampler) val;
                    long samplerHandle = ((VulkanGpuSampler) tvs.sampler()).vkSampler();
                    long viewHandle = ((VulkanGpuTextureView) tvs.view()).vkImageView();

                    MemoryUtil.memPutLong(curImgInfo + VkDescriptorImageInfo.SAMPLER, samplerHandle);
                    MemoryUtil.memPutLong(curImgInfo + VkDescriptorImageInfo.IMAGEVIEW, viewHandle);
                    MemoryUtil.memPutInt(curImgInfo + VkDescriptorImageInfo.IMAGELAYOUT, VK10.VK_IMAGE_LAYOUT_GENERAL);

                    MemoryUtil.memPutInt(curWrite + VkWriteDescriptorSet.DESCRIPTORTYPE, VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
                    MemoryUtil.memPutAddress(curWrite + VkWriteDescriptorSet.PIMAGEINFO, curImgInfo);

                    if (useStateCache) {
                        stateCache.recordSampler(i, samplerHandle, viewHandle, VK10.VK_IMAGE_LAYOUT_GENERAL);
                    }
                    curImgInfo += VkDescriptorImageInfo.SIZEOF;
                } else {
                    long viewHandle = extraTexelViews != null ? extraTexelViews[i] : firstTexelView;
                    MemoryUtil.memPutLong(curTexelView, viewHandle);

                    MemoryUtil.memPutInt(
                            curWrite + VkWriteDescriptorSet.DESCRIPTORTYPE,
                            VK10.VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER);
                    MemoryUtil.memPutAddress(curWrite + VkWriteDescriptorSet.PTEXELBUFFERVIEW, curTexelView);

                    if (useStateCache) {
                        stateCache.recordTexelBuffer(i, viewHandle);
                    }
                    curTexelView += Long.BYTES;
                }
                curWrite += VkWriteDescriptorSet.SIZEOF;
            }

            if (useCore) {
                VK14.nvkCmdPushDescriptorSet(
                        cb,
                        VK10.VK_PIPELINE_BIND_POINT_GRAPHICS,
                        pipelineLayout,
                        0,
                        writeCount,
                        writesAddr);
            } else {
                KHRPushDescriptor.nvkCmdPushDescriptorSetKHR(
                        cb,
                        VK10.VK_PIPELINE_BIND_POINT_GRAPHICS,
                        pipelineLayout,
                        0,
                        writeCount,
                        writesAddr);
            }
        }

        if (VulkanFastPathConfig.statsEnabled) {
            VulkanFastPathConfig.STAT_FAST_DESCRIPTOR_PUSHES.incrementAndGet();
        }
        return RESULT_PUSHED;
    }
}
