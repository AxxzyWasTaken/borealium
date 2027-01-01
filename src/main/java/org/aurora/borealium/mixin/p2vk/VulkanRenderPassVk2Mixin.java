package org.aurora.borealium.mixin.p2vk;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.backend.vulkan.Destroyable;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDebug;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPass;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPipeline;
import com.mojang.renderpearl.util.TextureViewAndSampler;
import it.unimi.dsi.fastutil.objects.ReferenceArrayList;
import it.unimi.dsi.fastutil.objects.ReferenceList;
import org.aurora.borealium.renderopt.TileLocalOitCaps;
import org.aurora.borealium.renderopt.TileLocalOitMapping;
import org.aurora.borealium.uma2.RenderPassInvalidationBridge;
import org.aurora.borealium.vk2.CommandBufferStateCache;
import org.aurora.borealium.vk2.DirectSwapchain;
import org.aurora.borealium.vk2.DirectSwapchainFlip;
import org.aurora.borealium.vk2.DirectTerrainDraws;
import org.aurora.borealium.vk2.DirectTerrainRenderPassAccess;
import org.aurora.borealium.vk2.DirectUmaUploads;
import org.aurora.borealium.vk2.FastPushDescriptorWriter;
import org.aurora.borealium.vk2.NativeCommandStreamEncoder;
import org.aurora.borealium.vk2.RenderPassUniformListPool;
import org.aurora.borealium.vk2.TexelBufferViewCache;
import org.aurora.borealium.vk2.VulkanCommandEncoderVk2Access;
import org.aurora.borealium.vk2.VulkanDeviceVk2Access;
import org.aurora.borealium.vk2.VulkanFastPathConfig;
import org.aurora.borealium.vk2.VulkanRenderPassTileLocalAccess;
import org.aurora.borealium.vk2.VulkanRenderPipelineVk2Access;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.EXTMultiDraw;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VKCapabilitiesDevice;
import org.lwjgl.vulkan.VkAllocationCallbacks;
import org.lwjgl.vulkan.VkBufferViewCreateInfo;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkViewport;
import org.lwjgl.vulkan.VkWriteDescriptorSet;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.util.List;
import java.util.function.Supplier;

/**
 * Enhances {@code VulkanRenderPass}:
 * <ul>
 *   <li>Narrows {@code vkCmdPushConstants} stage mask (both VK12 and VK10 call sites) to match
 *       the pipeline layout's narrowed {@code VkPushConstantRange.stageFlags}.</li>
 *   <li>Tracks bound vertex, index, indirect, uniform, and texel buffers as well as
 *       sampled images when scoped barriers are enabled.</li>
 *   <li>Caches persistent {@code VulkanGpuBuffer.Direct} texel-buffer {@code VkBufferView} handles
 *       per {@code (buffer, offset, range, format)} in {@code pushDescriptors()} via
 *       {@code @WrapOperation}, automatically deferring to {@code sgvulkanite} when loaded.</li>
 * </ul>
 */
@Mixin(value = VulkanRenderPass.class, remap = false, priority = 900)
public abstract class VulkanRenderPassVk2Mixin
        implements VulkanRenderPassTileLocalAccess, DirectTerrainRenderPassAccess {
    @Shadow
    @Final
    private VulkanDevice device;

    @Shadow
    @Final
    private VulkanCommandEncoder encoder;

    @Shadow
    @Final
    private VkCommandBuffer commandBuffer;

    @Shadow
    protected VulkanRenderPipeline pipeline;

    @Shadow
    private boolean anyDescriptorDirty;

    @Shadow
    @Final
    private boolean hasDepth;

    @Shadow
    @Final
    protected ReferenceList<Object> uniforms;

    @Shadow
    public abstract java.util.function.Supplier<String> getLabel();

    @Shadow
    private void pushDescriptors() {
        throw new AssertionError();
    }

    @Unique
    private long vk2$ibDirectBuf = 0L;

    @Unique
    private long vk2$ibDirectOffset = 0L;

    @Unique
    private boolean vk2$keptCachedBufferView = false;

    @Unique
    private boolean vk2$closedResourceSkipDraw = false;

    /** The bound pipeline has no variant for this mirrored pass, so its draws are skipped. */
    @Unique
    private boolean vk2$directVariantMissing = false;

    @Unique
    private long vk2$lastSeenInvalidationEpoch = 0L;

    @Unique
    private boolean vk2$tileLocalOitMode = false;

    @Unique
    private boolean vk2$tileLocalOitPipelineMissing = false;

    @Unique
    private long vk2$tileLocalMainColorImage = 0L;

    @Unique
    private long vk2$tileLocalTransientAccumImage = 0L;

    @Override
    public void vk2$enterTileLocalOitMode(long mainColorImage, long transientAccumImage) {
        this.vk2$tileLocalOitMode = true;
        this.vk2$tileLocalOitPipelineMissing = false;
        this.vk2$tileLocalMainColorImage = mainColorImage;
        this.vk2$tileLocalTransientAccumImage = transientAccumImage;
    }

    @Override
    public boolean vk2$isTileLocalOitMode() {
        return this.vk2$tileLocalOitMode;
    }

    @Override
    public void vk2$markTileLocalOitPipelineMissing() {
        this.vk2$tileLocalOitPipelineMissing = true;
    }

    @Override
    public void vk2$recycleUniformList() {
        RenderPassUniformListPool.recycle(this.uniforms);
    }

    @Override
    public String vk2$debugPipelineName() {
        VulkanRenderPipeline pipe = this.pipeline;
        if ((Object) pipe instanceof VulkanRenderPipelineVk2Access access) {
            return access.vk2$debugName();
        }
        return null;
    }

    @Override
    public String vk2$debugPassLabel() {
        java.util.function.Supplier<String> supplier = this.getLabel();
        if (supplier == null) {
            return null;
        }
        try {
            return supplier.get();
        } catch (Throwable ignored) {
            return null;
        }
    }

    @WrapOperation(
            method = "<init>",
            at = @At(
                    value = "NEW",
                    target = "()Lit/unimi/dsi/fastutil/objects/ReferenceArrayList;"
            ),
            require = 0
    )
    private ReferenceArrayList<Object> borealium$borrowPooledUniformList(Operation<ReferenceArrayList<Object>> original) {
        return RenderPassUniformListPool.borrow();
    }

    @Unique
    private CommandBufferStateCache vk2$stateCache() {
        return this.encoder instanceof VulkanCommandEncoderVk2Access access ? access.vk2$stateCache() : null;
    }

    @Unique
    private boolean vk2$syncExternalInvalidation(CommandBufferStateCache cache) {
        if (!((Object) this instanceof RenderPassInvalidationBridge bridge)) {
            return false;
        }
        long epoch = bridge.borealium$invalidationEpoch();
        if (epoch != this.vk2$lastSeenInvalidationEpoch) {
            this.vk2$lastSeenInvalidationEpoch = epoch;
            if (cache != null) {
                cache.invalidateAll();
            }
        }
        return bridge.borealium$hasExternalInvalidation();
    }

    @Inject(method = "setPipeline", at = @At("HEAD"), require = 0)
    private void borealium$clearClosedResourceSkipOnPipelineChange(CallbackInfo ci) {
        this.vk2$closedResourceSkipDraw = false;
    }

    @Inject(method = "setUniform", at = @At("HEAD"), require = 0)
    private void borealium$clearClosedResourceSkipOnUniformChange(CallbackInfo ci) {
        this.vk2$closedResourceSkipDraw = false;
    }

    @Unique
    private long vk2$currentSubmitIndex() {
        return this.encoder instanceof VulkanCommandEncoderVk2Access access ? access.vk2$currentSubmitIndex() : 0L;
    }

    @Unique
    private NativeCommandStreamEncoder vk2$stream() {
        return this.encoder instanceof VulkanCommandEncoderVk2Access access ? access.vk2$commandStream() : null;
    }

    @Unique
    private void vk2$flushStream() {
        if (this.encoder instanceof VulkanCommandEncoderVk2Access access) {
            access.vk2$flushCommandStream();
        }
    }

    @Unique
    private boolean vk2$detectForbiddenSelfSampleAndAbort() {
        if (!this.vk2$tileLocalOitMode || this.pipeline == null || this.uniforms == null) {
            return false;
        }
        List<BindGroupLayout.UniformDescription> descList = this.pipeline.uniforms();
        int count = Math.min(descList.size(), this.uniforms.size());
        for (int i = 0; i < count; i++) {
            BindGroupLayout.UniformDescription desc = descList.get(i);
            Object val = this.uniforms.get(i);
            if (val == null || desc == null || desc.type() != UniformType.COMBINED_IMAGE_SAMPLER) {
                continue;
            }
            if (val instanceof TextureViewAndSampler tvs
                    && tvs.view() instanceof VulkanGpuTextureView vkView
                    && vkView.texture() != null) {
                long vkImage = vkView.texture().vkImage();
                if (TileLocalOitMapping.isForbiddenSelfSampleInPass(
                        vkImage,
                        this.vk2$tileLocalMainColorImage,
                        this.vk2$tileLocalTransientAccumImage)) {
                    TileLocalOitCaps.markNonLocalReadDetected(
                            "non-local sampled read of bound tile-local OIT attachment");
                    if (this.encoder instanceof VulkanCommandEncoderVk2Access encAccess) {
                        encAccess.vk2$abortTileLocalOitPass(
                                "non-local sampled read of bound tile-local OIT attachment");
                    }
                    this.vk2$tileLocalOitPipelineMissing = true;
                    return true;
                }
            }
        }
        return false;
    }

    @Inject(
            method = {
                    "draw",
                    "drawIndexed",
                    "multiDraw(Ljava/nio/IntBuffer;III)V",
                    "multiDraw(Ljava/nio/IntBuffer;Ljava/nio/IntBuffer;I)V",
                    "multiDrawIndexed(Ljava/nio/IntBuffer;III)V",
                    "multiDrawIndexed(Lorg/lwjgl/PointerBuffer;Ljava/nio/IntBuffer;Ljava/nio/IntBuffer;I)V",
                    "drawIndirect",
                    "drawIndexedIndirect"
            },
            at = @At("HEAD"),
            cancellable = true,
            require = 0
    )
    private void borealium$suppressDrawOnAbortedTileLocalPipeline(CallbackInfo ci) {
        if (this.vk2$closedResourceSkipDraw || this.vk2$directVariantMissing) {
            ci.cancel();
            return;
        }
        if (!this.vk2$tileLocalOitMode) {
            return;
        }
        if (this.vk2$tileLocalOitPipelineMissing
                || (this.anyDescriptorDirty && vk2$detectForbiddenSelfSampleAndAbort())) {
            ci.cancel();
        }
    }

    @Unique
    private int vk2$effectivePushConstantStages(int fallbackStageFlags) {
        if ((Object) this.pipeline instanceof VulkanRenderPipelineVk2Access access) {
            return access.vk2$pushConstantStageFlags();
        }
        return fallbackStageFlags;
    }

    @WrapOperation(
            method = "<init>",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/VK12;vkCmdSetViewport(Lorg/lwjgl/vulkan/VkCommandBuffer;ILorg/lwjgl/vulkan/VkViewport$Buffer;)V"
            ),
            require = 1
    )
    private void borealium$streamSetViewport(
            VkCommandBuffer cb,
            int firstViewport,
            VkViewport.Buffer viewports,
            Operation<Void> original) {
        if (DirectSwapchain.passFlipped()) {
            int fbHeight = DirectSwapchain.framebufferHeight();
            for (int i = viewports.position(); i < viewports.limit(); i++) {
                VkViewport viewport = viewports.get(i);
                viewport.y(DirectSwapchainFlip.viewportY(fbHeight, viewport.y()));
                viewport.height(DirectSwapchainFlip.viewportHeight(viewport.height()));
            }
        }
        CommandBufferStateCache cache = vk2$stateCache();
        boolean extInv = vk2$syncExternalInvalidation(cache);
        if (cache != null && cb != null) {
            if (firstViewport == 0 && viewports != null && viewports.remaining() == 1) {
                VkViewport vp = viewports.get(viewports.position());
                boolean needsSet = cache.shouldSetViewport(
                        cb.address(), vp.x(), vp.y(), vp.width(), vp.height(), vp.minDepth(), vp.maxDepth());
                if (!extInv && !needsSet) {
                    return;
                }
            } else {
                cache.invalidateViewport();
            }
        }
        NativeCommandStreamEncoder stream = vk2$stream();
        if (stream != null && stream.encodeSetViewport(cb, firstViewport, viewports)) {
            return;
        }
        original.call(cb, firstViewport, viewports);
    }

    /**
     * RenderPearl's {@code private static void setScissor} is a pure pass-through setting
     * {@code VkRect2D(x, y, width, height)} and calling {@code VK12.vkCmdSetScissor}; its only
     * call sites in MC 26.3 are {@code <init>} and {@code enableScissor} ({@code disableScissor}
     * delegates to {@code enableScissor}). Negative coordinates fall back to {@code original}.
     */
    @WrapOperation(
            method = {"<init>", "enableScissor"},
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanRenderPass;setScissor(Lorg/lwjgl/system/MemoryStack;Lorg/lwjgl/vulkan/VkCommandBuffer;IIII)V"
            ),
            require = 1
    )
    private void borealium$streamSetScissor(
            MemoryStack stack,
            VkCommandBuffer cb,
            int x,
            int y,
            int width,
            int height,
            Operation<Void> original) {
        if (DirectSwapchain.passFlipped()) {
            int fbHeight = DirectSwapchain.framebufferHeight();
            int mirroredY = DirectSwapchainFlip.rectY(fbHeight, y, height);
            height = DirectSwapchainFlip.rectHeight(fbHeight, y, height);
            y = mirroredY;
        }
        CommandBufferStateCache cache = vk2$stateCache();
        boolean extInv = vk2$syncExternalInvalidation(cache);
        if (cache != null && cb != null) {
            if (x >= 0 && y >= 0 && width >= 0 && height >= 0) {
                boolean needsSet = cache.shouldSetScissor(cb.address(), x, y, width, height);
                if (!extInv && !needsSet) {
                    return;
                }
            } else {
                cache.invalidateScissor();
            }
        }
        NativeCommandStreamEncoder stream = vk2$stream();
        if (stream != null && stream.encodeSetScissor(cb, 0, x, y, width, height)) {
            return;
        }
        original.call(stack, cb, x, y, width, height);
    }

    @Unique
    private long vk2$selectDirectPipeline() {
        if (!((Object) this.pipeline instanceof VulkanRenderPipelineVk2Access access)) {
            return 0L;
        }
        if (access.vk2$directShaderFlags() != 0) {
            // This frame shows the effect mirrored; from the next one on, frames go offscreen.
            DirectSwapchain.markIncompatible(
                    this.pipeline, "a main target shader depends on the framebuffer's Y direction");
        }
        return access.vk2$directPipeline(this.hasDepth);
    }

    @WrapOperation(
            method = "setPipeline",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/VK12;vkCmdBindPipeline(Lorg/lwjgl/vulkan/VkCommandBuffer;IJ)V"
            ),
            require = 1
    )
    private void borealium$streamBindPipeline(
            VkCommandBuffer cb,
            int bindPoint,
            long pipelineHandle,
            Operation<Void> original) {
        long effectivePipeline = pipelineHandle;
        if (this.vk2$tileLocalOitMode) {
            long localHandle = (Object) this.pipeline instanceof VulkanRenderPipelineVk2Access acc
                    ? acc.vk2$tileLocalOitWithDepthPipeline()
                    : 0L;
            if (localHandle == 0L) {
                // Never bind a 1-attachment pipeline inside a 2-attachment local-read dynamic render pass
                this.vk2$tileLocalOitPipelineMissing = true;
                TileLocalOitCaps.markIncompatiblePipeline("missing 2-attachment tile-local accumulate pipeline handle");
                if (this.encoder instanceof VulkanCommandEncoderVk2Access encAccess) {
                    encAccess.vk2$abortTileLocalOitPass("missing 2-attachment tile-local accumulate pipeline handle");
                }
                return;
            }
            this.vk2$tileLocalOitPipelineMissing = false;
            effectivePipeline = localHandle;
        } else {
            this.vk2$tileLocalOitPipelineMissing = false;
        }
        this.vk2$directVariantMissing = false;
        if (DirectSwapchain.passFlipped()) {
            effectivePipeline = vk2$selectDirectPipeline();
            if (effectivePipeline == 0L) {
                this.vk2$directVariantMissing = true;
                DirectSwapchain.onVariantMissing(this.pipeline);
                return;
            }
        }
        CommandBufferStateCache cache = vk2$stateCache();
        boolean extInv = vk2$syncExternalInvalidation(cache);
        if (cache != null && cb != null && bindPoint == VK10.VK_PIPELINE_BIND_POINT_GRAPHICS) {
            boolean needsBind = cache.shouldBindGraphicsPipeline(cb.address(), effectivePipeline);
            if (!extInv && !needsBind) {
                return;
            }
        }
        NativeCommandStreamEncoder stream = vk2$stream();
        if (stream != null && stream.encodeBindPipeline(cb, bindPoint, effectivePipeline)) {
            return;
        }
        original.call(cb, bindPoint, effectivePipeline);
    }

    @WrapOperation(
            method = "pushConstants",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/VK12;vkCmdPushConstants(Lorg/lwjgl/vulkan/VkCommandBuffer;JIILjava/nio/ByteBuffer;)V"
            ),
            require = 1
    )
    private void borealium$narrowPushConstantCallStagesVk12(
            VkCommandBuffer cb,
            long layout,
            int stageFlags,
            int offset,
            ByteBuffer values,
            Operation<Void> original) {
        int effectiveStages = vk2$effectivePushConstantStages(stageFlags);
        NativeCommandStreamEncoder stream = vk2$stream();
        if (stream != null && stream.encodePushConstants(cb, layout, effectiveStages, offset, values)) {
            return;
        }
        original.call(cb, layout, effectiveStages, offset, values);
    }

    @WrapOperation(
            method = "pushConstants",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/VK10;vkCmdPushConstants(Lorg/lwjgl/vulkan/VkCommandBuffer;JIILjava/nio/ByteBuffer;)V"
            ),
            require = 0
    )
    private void borealium$narrowPushConstantCallStagesVk10(
            VkCommandBuffer cb,
            long layout,
            int stageFlags,
            int offset,
            ByteBuffer values,
            Operation<Void> original) {
        int effectiveStages = vk2$effectivePushConstantStages(stageFlags);
        NativeCommandStreamEncoder stream = vk2$stream();
        if (stream != null && stream.encodePushConstants(cb, layout, effectiveStages, offset, values)) {
            return;
        }
        original.call(cb, layout, effectiveStages, offset, values);
    }

    @WrapOperation(
            method = "setVertexBuffer",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanGpuBuffer;vkBuffer()J"
            ),
            require = 0
    )
    private long borealium$resolveDirectUmaVertexBuffer(VulkanGpuBuffer instance, Operation<Long> original) {
        long directBuf = DirectUmaUploads.resolveActiveVkBuffer(instance);
        if (directBuf != 0L) {
            DirectUmaUploads.markBound(instance, vk2$currentSubmitIndex());
            return directBuf;
        }
        return original.call(instance);
    }

    @WrapOperation(
            method = "setVertexBuffer",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;offset()J"
            ),
            require = 0
    )
    private long borealium$resolveDirectUmaVertexOffset(GpuBufferSlice slice, Operation<Long> original) {
        long baseOffset = original.call(slice);
        return slice != null ? DirectUmaUploads.resolveOffset(slice.buffer(), baseOffset) : baseOffset;
    }

    @WrapOperation(
            method = "setVertexBuffer",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/VK12;vkCmdBindVertexBuffers(Lorg/lwjgl/vulkan/VkCommandBuffer;ILjava/nio/LongBuffer;Ljava/nio/LongBuffer;)V"
            ),
            require = 1
    )
    private void borealium$streamBindVertexBuffers(
            VkCommandBuffer cb,
            int firstBinding,
            LongBuffer buffers,
            LongBuffer offsets,
            Operation<Void> original) {
        CommandBufferStateCache cache = vk2$stateCache();
        boolean extInv = vk2$syncExternalInvalidation(cache);
        if (cache != null && cb != null) {
            if (buffers != null && offsets != null && buffers.remaining() == 1 && offsets.remaining() == 1) {
                long bufHandle = buffers.get(buffers.position());
                long offVal = offsets.get(offsets.position());
                boolean needsBind = cache.shouldBindVertexBuffer(cb.address(), firstBinding, bufHandle, offVal);
                if (!extInv && !needsBind) {
                    return;
                }
            } else {
                cache.invalidateVertexBuffers();
            }
        }
        NativeCommandStreamEncoder stream = vk2$stream();
        if (stream != null && stream.encodeBindVertexBuffers(cb, firstBinding, buffers, offsets)) {
            return;
        }
        original.call(cb, firstBinding, buffers, offsets);
    }

    @WrapOperation(
            method = "setIndexBuffer",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/VK12;vkCmdBindIndexBuffer(Lorg/lwjgl/vulkan/VkCommandBuffer;JJI)V"
            ),
            require = 1
    )
    private void borealium$streamBindIndexBuffer(
            VkCommandBuffer cb,
            long buffer,
            long offset,
            int indexType,
            Operation<Void> original) {
        long effBuf = buffer;
        long effOffset = offset;
        if (this.vk2$ibDirectBuf != 0L) {
            effBuf = this.vk2$ibDirectBuf;
            effOffset = this.vk2$ibDirectOffset;
            this.vk2$ibDirectBuf = 0L;
            this.vk2$ibDirectOffset = 0L;
        }
        CommandBufferStateCache cache = vk2$stateCache();
        boolean extInv = vk2$syncExternalInvalidation(cache);
        if (cache != null && cb != null) {
            boolean needsBind = cache.shouldBindIndexBuffer(cb.address(), effBuf, effOffset, indexType);
            if (!extInv && !needsBind) {
                return;
            }
        }
        NativeCommandStreamEncoder stream = vk2$stream();
        if (stream != null && stream.encodeBindIndexBuffer(cb, effBuf, effOffset, indexType)) {
            return;
        }
        original.call(cb, effBuf, effOffset, indexType);
    }

    @WrapOperation(
            method = "draw",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/VK12;vkCmdDraw(Lorg/lwjgl/vulkan/VkCommandBuffer;IIII)V"
            ),
            require = 1
    )
    private void borealium$streamDraw(
            VkCommandBuffer cb,
            int vertexCount,
            int instanceCount,
            int firstVertex,
            int firstInstance,
            Operation<Void> original) {
        NativeCommandStreamEncoder stream = vk2$stream();
        if (stream != null && stream.encodeDraw(cb, vertexCount, instanceCount, firstVertex, firstInstance)) {
            return;
        }
        original.call(cb, vertexCount, instanceCount, firstVertex, firstInstance);
    }

    @WrapOperation(
            method = "drawIndexed",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/VK12;vkCmdDrawIndexed(Lorg/lwjgl/vulkan/VkCommandBuffer;IIIII)V"
            ),
            require = 1
    )
    private void borealium$streamDrawIndexed(
            VkCommandBuffer cb,
            int indexCount,
            int instanceCount,
            int firstIndex,
            int vertexOffset,
            int firstInstance,
            Operation<Void> original) {
        NativeCommandStreamEncoder stream = vk2$stream();
        if (stream != null && stream.encodeDrawIndexed(cb, indexCount, instanceCount, firstIndex, vertexOffset, firstInstance)) {
            return;
        }
        original.call(cb, indexCount, instanceCount, firstIndex, vertexOffset, firstInstance);
    }

    @WrapOperation(
            method = "drawIndirect",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/VK12;vkCmdDrawIndirect(Lorg/lwjgl/vulkan/VkCommandBuffer;JJII)V"
            ),
            require = 1
    )
    private void borealium$streamDrawIndirect(
            VkCommandBuffer cb,
            long buffer,
            long offset,
            int drawCount,
            int stride,
            Operation<Void> original) {
        NativeCommandStreamEncoder stream = vk2$stream();
        if (stream != null && stream.encodeDrawIndirect(cb, buffer, offset, drawCount, stride)) {
            return;
        }
        original.call(cb, buffer, offset, drawCount, stride);
    }

    @WrapOperation(
            method = "drawIndexedIndirect",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/VK12;vkCmdDrawIndexedIndirect(Lorg/lwjgl/vulkan/VkCommandBuffer;JJII)V"
            ),
            require = 1
    )
    private void borealium$streamDrawIndexedIndirect(
            VkCommandBuffer cb,
            long buffer,
            long offset,
            int drawCount,
            int stride,
            Operation<Void> original) {
        NativeCommandStreamEncoder stream = vk2$stream();
        if (stream != null && stream.encodeDrawIndexedIndirect(cb, buffer, offset, drawCount, stride)) {
            return;
        }
        original.call(cb, buffer, offset, drawCount, stride);
    }

    @WrapOperation(
            method = "pushDescriptors",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/KHRPushDescriptor;vkCmdPushDescriptorSetKHR(Lorg/lwjgl/vulkan/VkCommandBuffer;IJILorg/lwjgl/vulkan/VkWriteDescriptorSet$Buffer;)V"
            ),
            require = 1
    )
    private void borealium$flushStreamBeforePushDescriptorsKhr(
            VkCommandBuffer cb,
            int pipelineBindPoint,
            long layout,
            int set,
            VkWriteDescriptorSet.Buffer descriptorWrites,
            Operation<Void> original) {
        vk2$flushStream();
        original.call(cb, pipelineBindPoint, layout, set, descriptorWrites);
    }

    @WrapOperation(
            method = "pushDescriptors",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/VK14;vkCmdPushDescriptorSet(Lorg/lwjgl/vulkan/VkCommandBuffer;IJILorg/lwjgl/vulkan/VkWriteDescriptorSet$Buffer;)V"
            ),
            require = 0
    )
    private void borealium$flushStreamBeforePushDescriptorsCore(
            VkCommandBuffer cb,
            int pipelineBindPoint,
            long layout,
            int set,
            VkWriteDescriptorSet.Buffer descriptorWrites,
            Operation<Void> original) {
        vk2$flushStream();
        original.call(cb, pipelineBindPoint, layout, set, descriptorWrites);
    }

    @WrapOperation(
            method = "multiDraw(Ljava/nio/IntBuffer;III)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/EXTMultiDraw;nvkCmdDrawMultiEXT(Lorg/lwjgl/vulkan/VkCommandBuffer;IJIII)V"
            ),
            require = 1
    )
    private void borealium$flushStreamBeforeMultiDraw(
            VkCommandBuffer cb,
            int drawCount,
            long pVertexInfo,
            int instanceCount,
            int firstInstance,
            int stride,
            Operation<Void> original) {
        NativeCommandStreamEncoder stream = vk2$stream();
        if (stream != null && stream.encodeDrawMultiEXT(
                cb, drawCount, pVertexInfo, instanceCount, firstInstance, stride)) {
            return;
        }
        vk2$flushStream();
        original.call(cb, drawCount, pVertexInfo, instanceCount, firstInstance, stride);
    }

    @WrapOperation(
            method = "multiDrawIndexed(Ljava/nio/IntBuffer;III)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/EXTMultiDraw;nvkCmdDrawMultiIndexedEXT(Lorg/lwjgl/vulkan/VkCommandBuffer;IJIIIJ)V"
            ),
            require = 1
    )
    private void borealium$flushStreamBeforeMultiDrawIndexed(
            VkCommandBuffer cb,
            int drawCount,
            long pIndexInfo,
            int instanceCount,
            int firstInstance,
            int stride,
            long pVertexOffset,
            Operation<Void> original) {
        NativeCommandStreamEncoder stream = vk2$stream();
        if (stream != null && stream.encodeDrawMultiIndexedEXT(
                cb, drawCount, pIndexInfo, instanceCount, firstInstance, stride, pVertexOffset)) {
            return;
        }
        vk2$flushStream();
        original.call(cb, drawCount, pIndexInfo, instanceCount, firstInstance, stride, pVertexOffset);
    }

    @Inject(
            method = {
                    "multiDraw(Ljava/nio/IntBuffer;Ljava/nio/IntBuffer;I)V",
                    "multiDrawIndexed(Lorg/lwjgl/PointerBuffer;Ljava/nio/IntBuffer;Ljava/nio/IntBuffer;I)V",
                    "writeTimestamp"
            },
            at = @At("HEAD"),
            require = 1
    )
    private void borealium$flushStreamBeforeUnstreamedPassCommand(CallbackInfo ci) {
        vk2$flushStream();
    }

    @WrapOperation(
            method = "pushDebugGroup",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanDebug;beginDebugGroup(Lorg/lwjgl/vulkan/VkCommandBuffer;Ljava/util/function/Supplier;)V"
            ),
            require = 1
    )
    private void borealium$gateBeginDebugGroup(
            VulkanDebug debug,
            VkCommandBuffer cb,
            Supplier<String> label,
            Operation<Void> original) {
        if (!VulkanFastPathConfig.isVulkanDebugLabelsActive()) {
            return;
        }
        vk2$flushStream();
        original.call(debug, cb, label);
    }

    @WrapOperation(
            method = "popDebugGroup",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanDebug;endDebugGroup(Lorg/lwjgl/vulkan/VkCommandBuffer;)V"
            ),
            require = 1
    )
    private void borealium$gateEndDebugGroup(
            VulkanDebug debug,
            VkCommandBuffer cb,
            Operation<Void> original) {
        if (!VulkanFastPathConfig.isVulkanDebugLabelsActive()) {
            return;
        }
        vk2$flushStream();
        original.call(debug, cb);
    }

    @Inject(method = "setVertexBuffer", at = @At("HEAD"), require = 0)
    private void borealium$trackVertexBufferRead(int slot, GpuBufferSlice slice, CallbackInfo ci) {
        if (slice != null && slice.buffer() instanceof VulkanGpuBuffer vkBuf) {
            DirectUmaUploads.markBound(vkBuf, vk2$currentSubmitIndex());
            if (VulkanFastPathConfig.isScopedBarriersEnabled()
                    && this.encoder instanceof VulkanCommandEncoderVk2Access encAccess) {
                encAccess.vk2$recordBufferRead(DirectUmaUploads.resolveVkBuffer(vkBuf));
            }
        }
    }

    @Inject(method = "setIndexBuffer", at = @At("HEAD"), require = 0)
    private void borealium$trackIndexBufferRead(GpuBuffer buffer, IndexType indexType, CallbackInfo ci) {
        this.vk2$ibDirectBuf = 0L;
        this.vk2$ibDirectOffset = 0L;
        if (buffer instanceof VulkanGpuBuffer vkBuf) {
            long directBuf = DirectUmaUploads.resolveActiveVkBuffer(vkBuf);
            if (directBuf != 0L) {
                this.vk2$ibDirectBuf = directBuf;
                this.vk2$ibDirectOffset = DirectUmaUploads.resolveOffset(vkBuf, 0L);
                DirectUmaUploads.markBound(vkBuf, vk2$currentSubmitIndex());
            }
            if (VulkanFastPathConfig.isScopedBarriersEnabled()
                    && this.encoder instanceof VulkanCommandEncoderVk2Access encAccess) {
                encAccess.vk2$recordBufferRead(directBuf != 0L ? directBuf : vkBuf.vkBuffer());
            }
        }
    }

    @Inject(method = "setIndexBuffer", at = @At("RETURN"), require = 0)
    private void borealium$clearDirectIndexBufferState(GpuBuffer buffer, IndexType indexType, CallbackInfo ci) {
        this.vk2$ibDirectBuf = 0L;
        this.vk2$ibDirectOffset = 0L;
    }

    @Inject(method = "drawIndirect", at = @At("HEAD"), require = 0)
    private void borealium$trackDrawIndirectBufferRead(GpuBufferSlice slice, int drawCount, CallbackInfo ci) {
        if (VulkanFastPathConfig.isScopedBarriersEnabled()
                && slice != null
                && slice.buffer() instanceof VulkanGpuBuffer vkBuf
                && this.encoder instanceof VulkanCommandEncoderVk2Access encAccess) {
            encAccess.vk2$recordBufferRead(vkBuf.vkBuffer());
        }
    }

    @Inject(method = "drawIndexedIndirect", at = @At("HEAD"), require = 0)
    private void borealium$trackDrawIndexedIndirectBufferRead(GpuBufferSlice slice, int drawCount, CallbackInfo ci) {
        if (VulkanFastPathConfig.isScopedBarriersEnabled()
                && slice != null
                && slice.buffer() instanceof VulkanGpuBuffer vkBuf
                && this.encoder instanceof VulkanCommandEncoderVk2Access encAccess) {
            encAccess.vk2$recordBufferRead(vkBuf.vkBuffer());
        }
    }

    @Inject(method = "pushDescriptors", at = @At("HEAD"), cancellable = true, require = 0)
    private void borealium$trackDescriptorsAndEnsureSampledVisibility(CallbackInfo ci) {
        this.vk2$keptCachedBufferView = false;
        if (this.vk2$tileLocalOitMode && this.vk2$tileLocalOitPipelineMissing) {
            ci.cancel();
            return;
        }
        if (!this.anyDescriptorDirty || this.pipeline == null) {
            return;
        }
        VulkanCommandEncoderVk2Access encAccess =
                this.encoder instanceof VulkanCommandEncoderVk2Access acc ? acc : null;
        boolean trackScoped = VulkanFastPathConfig.isScopedBarriersEnabled() && encAccess != null;
        boolean checkSampledReady = encAccess != null
                && (trackScoped
                        || VulkanFastPathConfig.isOptimalAttachmentLayoutsEnabled()
                        || VulkanFastPathConfig.isRenderPassCoalescingEnabled());
        boolean fastPush = VulkanFastPathConfig.isFastPushDescriptorsEnabled();
        if (!checkSampledReady && !this.vk2$tileLocalOitMode && !fastPush) {
            return;
        }

        List<BindGroupLayout.UniformDescription> descList = this.pipeline.uniforms();
        int count = Math.min(descList.size(), this.uniforms.size());
        if (checkSampledReady || this.vk2$tileLocalOitMode) {
            for (int i = 0; i < count; i++) {
                BindGroupLayout.UniformDescription desc = descList.get(i);
                Object val = this.uniforms.get(i);
                if (val == null || desc == null) {
                    continue;
                }
                UniformType type = desc.type();
                if (type == UniformType.UNIFORM_BUFFER || type == UniformType.TEXEL_BUFFER) {
                    if (val instanceof GpuBufferSlice slice && slice.buffer() instanceof VulkanGpuBuffer vkBuf) {
                        if (encAccess != null) {
                            DirectUmaUploads.markBound(vkBuf, encAccess.vk2$currentSubmitIndex());
                        }
                        if (trackScoped) {
                            encAccess.vk2$recordBufferRead(DirectUmaUploads.resolveVkBuffer(vkBuf));
                        }
                    }
                } else if (type == UniformType.COMBINED_IMAGE_SAMPLER) {
                    if (val instanceof TextureViewAndSampler tvs
                            && tvs.view() instanceof VulkanGpuTextureView vkView
                            && vkView.texture() != null) {
                        long vkImage = vkView.texture().vkImage();
                        if (this.vk2$tileLocalOitMode
                                && TileLocalOitMapping.isForbiddenSelfSampleInPass(
                                        vkImage,
                                        this.vk2$tileLocalMainColorImage,
                                        this.vk2$tileLocalTransientAccumImage)) {
                            TileLocalOitCaps.markNonLocalReadDetected(
                                    "non-local sampled read of bound tile-local OIT attachment");
                            if (encAccess != null) {
                                encAccess.vk2$abortTileLocalOitPass(
                                        "non-local sampled read of bound tile-local OIT attachment");
                            }
                            this.vk2$tileLocalOitPipelineMissing = true;
                            ci.cancel();
                            return;
                        }
                        if (checkSampledReady) {
                            encAccess.vk2$ensureSampledImageReadyInsidePass(vkImage);
                            if (trackScoped) {
                                encAccess.vk2$recordImageSampled(vkImage);
                            }
                        }
                    }
                }
            }
        }

        CommandBufferStateCache cache = encAccess != null ? encAccess.vk2$stateCache() : null;
        boolean extInv = vk2$syncExternalInvalidation(cache);
        if (fastPush && !extInv) {
            long layoutCompatKey = (Object) this.pipeline instanceof VulkanRenderPipelineVk2Access pAcc
                    ? pAcc.vk2$set0LayoutCompatKey()
                    : 0L;
            int res = FastPushDescriptorWriter.tryPush(
                    this.commandBuffer,
                    this.pipeline.pipelineLayout(),
                    layoutCompatKey,
                    descList,
                    this.uniforms,
                    cache,
                    encAccess,
                    this.device,
                    this.encoder);
            if (res == FastPushDescriptorWriter.RESULT_SKIPPED_UNCHANGED
                    || res == FastPushDescriptorWriter.RESULT_PUSHED) {
                this.vk2$closedResourceSkipDraw = false;
                this.anyDescriptorDirty = false;
                if ((Object) this instanceof RenderPassInvalidationBridge bridge) {
                    bridge.borealium$markDescriptorsPushed();
                }
                ci.cancel();
                return;
            }
            if (res == FastPushDescriptorWriter.RESULT_CLOSED_RESOURCE) {
                this.vk2$closedResourceSkipDraw = true;
                this.anyDescriptorDirty = false;
                ci.cancel();
                return;
            }
            // RESULT_FALLBACK: cache descriptors already invalidated inside tryPush; fall through
        } else if (cache != null) {
            // External invalidation or fastPush disabled: keep cross-pass cache conservative
            cache.invalidateDescriptors();
        }
    }

    @Inject(method = "pushDescriptors", at = @At("RETURN"), require = 0)
    private void borealium$resetKeptBufferViewFlagOnReturn(CallbackInfo ci) {
        this.vk2$keptCachedBufferView = false;
    }

    @Unique
    private boolean vk2$isPersistentDirectBuffer(long vkBuffer) {
        if (vkBuffer == 0L || this.uniforms == null) {
            return false;
        }
        int n = this.uniforms.size();
        for (int i = 0; i < n; i++) {
            Object val = this.uniforms.get(i);
            if (val instanceof GpuBufferSlice slice
                    && DirectUmaUploads.isPersistentDirectVkBuffer(slice.buffer(), vkBuffer)) {
                return true;
            }
        }
        return false;
    }

    @WrapOperation(
            method = "pushDescriptors",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/VK12;vkCreateBufferView(Lorg/lwjgl/vulkan/VkDevice;Lorg/lwjgl/vulkan/VkBufferViewCreateInfo;Lorg/lwjgl/vulkan/VkAllocationCallbacks;Ljava/nio/LongBuffer;)I"
            ),
            require = 0
    )
    private int borealium$cacheTexelBufferView(
            VkDevice vkDevice,
            VkBufferViewCreateInfo createInfo,
            VkAllocationCallbacks allocator,
            LongBuffer pView,
            Operation<Integer> original) {
        this.vk2$keptCachedBufferView = false;
        if (!TexelBufferViewCache.isCacheActive()
                || !(this.device instanceof VulkanDeviceVk2Access devAccess)) {
            return original.call(vkDevice, createInfo, allocator, pView);
        }

        long vkBuffer = createInfo.buffer();
        if (!vk2$isPersistentDirectBuffer(vkBuffer)) {
            return original.call(vkDevice, createInfo, allocator, pView);
        }
        long offset = createInfo.offset();
        long range = createInfo.range();
        int format = createInfo.format();

        TexelBufferViewCache cache = devAccess.vk2$bufferViewCache();
        long cached = cache.get(vkBuffer, offset, range, format);
        if (cached != 0L) {
            pView.put(0, cached);
            this.vk2$keptCachedBufferView = true;
            return VK12.VK_SUCCESS;
        }

        int result = original.call(vkDevice, createInfo, allocator, pView);
        if (result == VK12.VK_SUCCESS) {
            long created = pView.get(0);
            if (created != 0L) {
                cache.put(vkBuffer, offset, range, format, created, evicted ->
                        this.encoder.queueForDestroy(() ->
                                VK10.vkDestroyBufferView(this.device.vkDevice(), evicted, null)));
                this.vk2$keptCachedBufferView = true;
            }
        }
        return result;
    }

    @WrapOperation(
            method = "pushDescriptors",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanGpuBuffer;vkBuffer()J"
            ),
            require = 0
    )
    private long borealium$resolveDirectUmaPushDescBuffer(VulkanGpuBuffer instance, Operation<Long> original) {
        long directBuf = DirectUmaUploads.resolveActiveVkBuffer(instance);
        if (directBuf != 0L) {
            DirectUmaUploads.markBound(instance, vk2$currentSubmitIndex());
            return directBuf;
        }
        return original.call(instance);
    }

    @WrapOperation(
            method = "pushDescriptors",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;offset()J"
            ),
            require = 0
    )
    private long borealium$resolveDirectUmaPushDescOffset(GpuBufferSlice slice, Operation<Long> original) {
        long baseOffset = original.call(slice);
        return slice != null ? DirectUmaUploads.resolveOffset(slice.buffer(), baseOffset) : baseOffset;
    }

    @WrapOperation(
            method = "pushDescriptors",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanCommandEncoder;queueForDestroy(Lcom/mojang/renderpearl/backend/vulkan/Destroyable;)V"
            ),
            require = 0
    )
    private void borealium$retainCachedTexelBufferView(
            VulkanCommandEncoder instance,
            Destroyable destroyable,
            Operation<Void> original) {
        if (this.vk2$keptCachedBufferView) {
            this.vk2$keptCachedBufferView = false;
            return;
        }
        original.call(instance, destroyable);
    }

    @Unique
    private boolean vk2$prepareDirectTerrainDraw() {
        if (this.vk2$closedResourceSkipDraw || this.vk2$directVariantMissing) {
            return false;
        }
        if (this.vk2$tileLocalOitMode
                && (this.vk2$tileLocalOitPipelineMissing
                        || (this.anyDescriptorDirty && vk2$detectForbiddenSelfSampleAndAbort()))) {
            return false;
        }
        if (this.anyDescriptorDirty) {
            this.pushDescriptors();
        }
        return !this.vk2$closedResourceSkipDraw
                && !this.vk2$directVariantMissing
                && (!this.vk2$tileLocalOitMode || !this.vk2$tileLocalOitPipelineMissing);
    }

    @Override
    public boolean vk2$drawIndexedBatchFromIndirect(long pCommandsAddr, int drawCount) {
        if (drawCount <= 0 || pCommandsAddr == 0L) {
            return true;
        }
        if (!vk2$prepareDirectTerrainDraw()) {
            return true;
        }
        VkCommandBuffer cb = this.commandBuffer;
        if (cb == null) {
            return false;
        }
        NativeCommandStreamEncoder stream = vk2$stream();
        if (stream != null && stream.encodeDrawIndexedBatchFromIndirect(cb, pCommandsAddr, drawCount)) {
            DirectTerrainDraws.recordDirectBatch(drawCount);
            return true;
        }
        vk2$flushStream();
        long cur = pCommandsAddr;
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
        DirectTerrainDraws.recordDirectBatch(drawCount);
        return true;
    }

    @Override
    public boolean vk2$drawIndexedBatchFromMultiDraw(long pCommandsAddr, int drawCount) {
        if (drawCount <= 0 || pCommandsAddr == 0L) {
            return true;
        }
        if (!vk2$prepareDirectTerrainDraw()) {
            return true;
        }
        VkCommandBuffer cb = this.commandBuffer;
        if (cb == null) {
            return false;
        }
        NativeCommandStreamEncoder stream = vk2$stream();
        if (stream != null && stream.encodeDrawIndexedBatchFromMultiDraw(cb, pCommandsAddr, drawCount)) {
            DirectTerrainDraws.recordDirectBatch(drawCount);
            return true;
        }
        vk2$flushStream();
        VKCapabilitiesDevice caps = cb.getCapabilities();
        if (DirectTerrainDraws.isTerrainMultiDrawEnabled()
                && caps != null
                && caps.vkCmdDrawMultiIndexedEXT != 0L) {
            EXTMultiDraw.nvkCmdDrawMultiIndexedEXT(cb, drawCount, pCommandsAddr, 1, 0, 12, 0L);
        } else {
            long cur = pCommandsAddr;
            for (int i = 0; i < drawCount; i++) {
                int firstIndex = MemoryUtil.memGetInt(cur);
                int indexCount = MemoryUtil.memGetInt(cur + 4L);
                int vertexOffset = MemoryUtil.memGetInt(cur + 8L);
                VK12.vkCmdDrawIndexed(cb, indexCount, 1, firstIndex, vertexOffset, 0);
                cur += 12L;
            }
        }
        DirectTerrainDraws.recordDirectBatch(drawCount);
        return true;
    }
}
