package org.aurora.borealium.mixin.p2uma;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSampler;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPass;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPipeline;
import com.mojang.renderpearl.backend.vulkan.checkpoints.CheckpointExtension;
import com.mojang.renderpearl.util.TextureViewAndSampler;
import it.unimi.dsi.fastutil.objects.ReferenceList;
import org.aurora.borealium.renderopt.TileLocalOitCaps;
import org.aurora.borealium.uma2.RenderPassInvalidationBridge;
import org.aurora.borealium.uma2.RenderPassStateTracker;
import org.aurora.borealium.uma2.UmaHardwareGate;
import org.aurora.borealium.vk2.DirectSwapchain;
import org.aurora.borealium.vk2.DirectUmaUploads;
import org.aurora.borealium.vk2.FastPushDescriptorWriter;
import org.aurora.borealium.vk2.NativeCommandStreamEncoder;
import org.aurora.borealium.vk2.VulkanCommandEncoderVk2Access;
import org.aurora.borealium.vk2.VulkanCoreDispatch;
import org.aurora.borealium.vk2.VulkanFastPathConfig;
import org.aurora.borealium.vk2.VulkanRenderPassTileLocalAccess;
import org.aurora.borealium.vk2.VulkanRenderPipelineVk2Access;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkWriteDescriptorSet;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;
import java.util.function.Supplier;

/**
 * RenderPearl {@link VulkanRenderPass} Vulkan command elision and native command-stream batching
 * for push descriptors and {@code VK_EXT_multi_draw}, compatible with {@code sgvulkanite}.
 *
 * <p>Elides redundant {@code vkCmdBindPipeline}, {@code vkCmdBindVertexBuffers},
 * {@code vkCmdBindIndexBuffer}, {@code vkCmdSetScissor}, and unchanged descriptor pushes within a
 * render pass. Routes non-texel push descriptors directly into {@link NativeCommandStreamEncoder}
 * (including when all bindings are dirty) so entire passes batch into a single native Panama FFM
 * flush with zero {@code MemoryStack} allocations or mid-pass flushes. Whenever a
 * {@code TEXEL_BUFFER} binding is dirty or an external hook (e.g., {@code sgvulkanite})
 * invalidates state, falls through cleanly to vanilla {@code pushDescriptors()} so external
 * {@code vkCreateBufferView} caches and custom draws remain 100% intact.</p>
 */
@Mixin(value = VulkanRenderPass.class, remap = false)
public abstract class VulkanRenderPassMixin implements RenderPassInvalidationBridge {
    @Shadow
    @Final
    private RenderPass.RenderArea renderArea;

    @Shadow
    @Final
    private int outputWidth;

    @Shadow
    @Final
    private int outputHeight;

    @Shadow
    @Final
    private boolean hasDepth;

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
    protected ReferenceList<Object> uniforms;

    @Unique
    private RenderPassStateTracker borealium$tracker;

    @Unique
    private boolean borealium$externalInvalidation;

    @Unique
    private boolean borealium$disabledDirty;

    @Unique
    private long borealium$invalidationEpoch;

    @Inject(
            method = "<init>(Lcom/mojang/renderpearl/backend/vulkan/VulkanDevice;Lcom/mojang/renderpearl/backend/vulkan/VulkanCommandEncoder;Lorg/lwjgl/vulkan/VkCommandBuffer;Lcom/mojang/renderpearl/backend/vulkan/checkpoints/CheckpointExtension$CheckpointStorage;Lcom/mojang/renderpearl/api/commands/RenderPass$RenderArea;IIZLjava/util/function/Supplier;)V",
            at = @At("RETURN")
    )
    private void borealium$initRenderPassTracker(
            VulkanDevice device,
            VulkanCommandEncoder encoder,
            VkCommandBuffer cb,
            CheckpointExtension.CheckpointStorage checkpointStorage,
            RenderPass.RenderArea area,
            int width,
            int height,
            boolean hasDepth,
            Supplier<String> label,
            CallbackInfo ci
    ) {
        RenderPassStateTracker tracker = this.encoder instanceof VulkanCommandEncoderVk2Access access
                ? access.vk2$borrowStateTracker()
                : new RenderPassStateTracker();
        this.borealium$tracker = tracker;
        if (area != null) {
            tracker.beginPass(area.x(), area.y(), area.width(), area.height());
        } else {
            tracker.beginPass(0, 0, width, height);
        }
        borealium$externalInvalidation = false;
        borealium$disabledDirty = false;
    }

    @Unique
    private RenderPassStateTracker borealium$tracker() {
        RenderPassStateTracker tracker = this.borealium$tracker;
        if (tracker == null) {
            tracker = new RenderPassStateTracker();
            this.borealium$tracker = tracker;
        }
        return tracker;
    }

    @Override
    public void borealium$releaseStateTracker() {
        RenderPassStateTracker tracker = this.borealium$tracker;
        if (tracker != null) {
            this.borealium$tracker = null;
            if (this.encoder instanceof VulkanCommandEncoderVk2Access access) {
                access.vk2$releaseStateTracker(tracker);
            }
        }
    }

    @Unique
    private void borealium$syncDisabledTransition() {
        if (borealium$disabledDirty) {
            borealium$disabledDirty = false;
            borealium$invalidateTrackedState();
        }
    }

    @Override
    public boolean borealium$hasExternalInvalidation() {
        return borealium$externalInvalidation;
    }

    @Override
    public long borealium$invalidationEpoch() {
        return borealium$invalidationEpoch;
    }

    @Unique
    private long borealium$currentSubmitIndex() {
        return this.encoder instanceof VulkanCommandEncoderVk2Access access ? access.vk2$currentSubmitIndex() : 0L;
    }

    @Unique
    private NativeCommandStreamEncoder borealium$commandStream() {
        return this.encoder instanceof VulkanCommandEncoderVk2Access access ? access.vk2$commandStream() : null;
    }

    @Unique
    private void borealium$flushCommandStream() {
        if (this.encoder instanceof VulkanCommandEncoderVk2Access access) {
            access.vk2$flushCommandStream();
        }
    }

    @Override
    public void borealium$invalidateTrackedState() {
        borealium$flushCommandStream();
        borealium$tracker().invalidateAll();
        borealium$externalInvalidation = true;
        borealium$invalidationEpoch++;
    }

    @Override
    public void borealium$markDescriptorsPushed() {
        borealium$tracker().markDescriptorsPushed();
    }

    @Inject(method = "setPipeline(Lcom/mojang/renderpearl/backend/api/BackendRenderPipeline;)V", at = @At("HEAD"), cancellable = true)
    private void borealium$elidePipelineBind(BackendRenderPipeline backendPipeline, CallbackInfo ci) {
        if (!UmaHardwareGate.isPhase2UmaActive()) {
            borealium$disabledDirty = true;
            return;
        }
        borealium$syncDisabledTransition();
        if (!(backendPipeline instanceof VulkanRenderPipeline vkPipe)) {
            return;
        }
        boolean tileLocal = (Object) this instanceof VulkanRenderPassTileLocalAccess tl && tl.vk2$isTileLocalOitMode();
        long vkHandle;
        if (tileLocal) {
            vkHandle = (Object) vkPipe instanceof VulkanRenderPipelineVk2Access acc
                    ? acc.vk2$tileLocalOitWithDepthPipeline()
                    : 0L;
            if (vkHandle == 0L) {
                // Never elide when the 2-attachment tile-local pipeline variant is missing;
                // let vanilla setPipeline -> VulkanRenderPassVk2Mixin cleanly abort tile-local OIT.
                borealium$tracker().invalidateDescriptors();
                return;
            }
        } else {
            vkHandle = this.hasDepth ? vkPipe.withDepthPipeline() : vkPipe.withoutDepthPipeline();
        }
        long layout = vkPipe.pipelineLayout();
        boolean samePipelineObj = (this.pipeline == vkPipe);
        RenderPassStateTracker tracker = borealium$tracker();
        boolean needsBind = tracker.shouldBindPipeline(vkHandle, layout);
        if (!borealium$externalInvalidation && samePipelineObj && !needsBind) {
            ci.cancel();
            return;
        }
        if (!samePipelineObj) {
            // Vanilla setPipeline clears this.uniforms; ensure descriptor tracker stays synchronized.
            tracker.invalidateDescriptors();
        }
        // Keep borealium$externalInvalidation set until pushDescriptors() completes cleanly
        // so VB/IB/scissor/descriptor setters cannot elide against stale external CB state.
    }

    @Inject(method = "setUniform(ILjava/lang/Object;)V", at = @At("HEAD"), cancellable = true)
    private void borealium$elideUnchangedUniform(int index, Object value, CallbackInfo ci) {
        if (!UmaHardwareGate.isPhase2UmaActive()) {
            borealium$disabledDirty = true;
            return;
        }
        borealium$syncDisabledTransition();
        RenderPassStateTracker tracker = borealium$tracker();
        if (this.pipeline == null || value == null || borealium$externalInvalidation) {
            tracker.invalidateDescriptors();
            return;
        }
        List<BindGroupLayout.UniformDescription> descList = this.pipeline.uniforms();
        if (index < 0 || index >= descList.size()) {
            return;
        }
        UniformType type = descList.get(index).type();
        boolean changed = true;
        if (type == UniformType.UNIFORM_BUFFER && value instanceof GpuBufferSlice slice
                && slice.buffer() instanceof VulkanGpuBuffer vkBuf) {
            long bufHandle = DirectUmaUploads.resolveVkBuffer(vkBuf);
            long bufOffset = DirectUmaUploads.resolveOffset(vkBuf, slice.offset());
            DirectUmaUploads.markBound(vkBuf, borealium$currentSubmitIndex());
            changed = tracker.updateBufferBinding(index, bufHandle, bufOffset, slice.length());
        } else if (type == UniformType.COMBINED_IMAGE_SAMPLER && value instanceof TextureViewAndSampler tvs
                && tvs.view() instanceof VulkanGpuTextureView vkView
                && tvs.sampler() instanceof VulkanGpuSampler vkSampler) {
            changed = tracker.updateSamplerBinding(index, vkView.vkImageView(), vkSampler.vkSampler());
        } else if (type == UniformType.TEXEL_BUFFER && value instanceof GpuBufferSlice slice
                && slice.buffer() instanceof VulkanGpuBuffer vkBuf) {
            long bufHandle = DirectUmaUploads.resolveVkBuffer(vkBuf);
            long bufOffset = DirectUmaUploads.resolveOffset(vkBuf, slice.offset());
            DirectUmaUploads.markBound(vkBuf, borealium$currentSubmitIndex());
            changed = tracker.updateTexelBinding(index, bufHandle, bufOffset, slice.length());
        } else {
            tracker.invalidateDescriptors();
            return;
        }

        if (!changed) {
            this.uniforms.set(index, value);
            ci.cancel();
        }
    }

    @Inject(method = "enableScissor(IIII)V", at = @At("HEAD"), cancellable = true)
    private void borealium$elideRedundantScissor(int x, int y, int width, int height, CallbackInfo ci) {
        if (!UmaHardwareGate.isPhase2UmaActive()) {
            borealium$disabledDirty = true;
            return;
        }
        borealium$syncDisabledTransition();
        RenderPassStateTracker tracker = borealium$tracker();
        if (!borealium$externalInvalidation && !tracker.shouldSetScissor(x, y, width, height)) {
            ci.cancel();
        } else if (borealium$externalInvalidation) {
            tracker.shouldSetScissor(x, y, width, height);
        }
    }

    @Inject(method = "setVertexBuffer(ILcom/mojang/renderpearl/api/buffers/GpuBufferSlice;)V", at = @At("HEAD"), cancellable = true)
    private void borealium$elideRedundantVertexBuffer(int slot, GpuBufferSlice slice, CallbackInfo ci) {
        if (!UmaHardwareGate.isPhase2UmaActive()) {
            borealium$disabledDirty = true;
            return;
        }
        borealium$syncDisabledTransition();
        if (slice == null) {
            return;
        }
        if (!(slice.buffer() instanceof VulkanGpuBuffer vkBuf)) {
            return;
        }
        long handle = DirectUmaUploads.resolveVkBuffer(vkBuf);
        long offset = DirectUmaUploads.resolveOffset(vkBuf, slice.offset());
        DirectUmaUploads.markBound(vkBuf, borealium$currentSubmitIndex());
        RenderPassStateTracker tracker = borealium$tracker();
        if (!borealium$externalInvalidation && !tracker.shouldBindVertexBuffer(slot, handle, offset)) {
            ci.cancel();
        } else if (borealium$externalInvalidation) {
            tracker.shouldBindVertexBuffer(slot, handle, offset);
        }
    }

    @Inject(
            method = "setIndexBuffer(Lcom/mojang/renderpearl/api/buffers/GpuBuffer;Lcom/mojang/renderpearl/api/pipeline/IndexType;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void borealium$elideRedundantIndexBuffer(GpuBuffer buffer, IndexType type, CallbackInfo ci) {
        if (!UmaHardwareGate.isPhase2UmaActive()) {
            borealium$disabledDirty = true;
            return;
        }
        borealium$syncDisabledTransition();
        if (!(buffer instanceof VulkanGpuBuffer vkBuf) || type == null) {
            return;
        }
        int vkType = type == IndexType.SHORT ? VK10.VK_INDEX_TYPE_UINT16 : VK10.VK_INDEX_TYPE_UINT32;
        long handle = DirectUmaUploads.resolveVkBuffer(vkBuf);
        DirectUmaUploads.markBound(vkBuf, borealium$currentSubmitIndex());
        boolean hasDirectRing = DirectUmaUploads.hasActiveRing(vkBuf);
        RenderPassStateTracker tracker = borealium$tracker();
        if (!borealium$externalInvalidation && !hasDirectRing
                && !tracker.shouldBindIndexBuffer(handle, vkType)) {
            ci.cancel();
        } else {
            tracker.shouldBindIndexBuffer(handle, vkType);
        }
    }

    @Inject(method = "pushDescriptors()V", at = @At("HEAD"), cancellable = true)
    private void borealium$pushDirtyDescriptorsFastPath(CallbackInfo ci) {
        if (!UmaHardwareGate.isPhase2UmaActive()) {
            borealium$disabledDirty = true;
            return;
        }
        borealium$syncDisabledTransition();
        if (!this.anyDescriptorDirty || this.pipeline == null) {
            return;
        }
        if (borealium$externalInvalidation) {
            // Re-bind pipeline defensively in case an external raw CB hook (e.g. sgvulkanite) switched pipelines.
            borealium$flushCommandStream();
            long vkHandle;
            if ((Object) this instanceof VulkanRenderPassTileLocalAccess tl && tl.vk2$isTileLocalOitMode()) {
                vkHandle = (Object) this.pipeline instanceof VulkanRenderPipelineVk2Access acc
                        ? acc.vk2$tileLocalOitWithDepthPipeline()
                        : 0L;
                if (vkHandle == 0L) {
                    // Never bind a 1-attachment pipeline inside a 2-attachment tile-local OIT pass.
                    tl.vk2$markTileLocalOitPipelineMissing();
                    TileLocalOitCaps.markIncompatiblePipeline("missing 2-attachment tile-local accumulate pipeline handle");
                    if (this.encoder instanceof VulkanCommandEncoderVk2Access encAccess) {
                        encAccess.vk2$abortTileLocalOitPass("missing 2-attachment tile-local accumulate pipeline handle");
                    }
                    ci.cancel();
                    return;
                }
            } else if (DirectSwapchain.passFlipped()) {
                vkHandle = (Object) this.pipeline instanceof VulkanRenderPipelineVk2Access acc
                        ? acc.vk2$directPipeline(this.hasDepth)
                        : 0L;
                if (vkHandle == 0L) {
                    // setPipeline() already flagged the missing variant, and draws are suppressed.
                    ci.cancel();
                    return;
                }
            } else {
                vkHandle = this.hasDepth ? this.pipeline.withDepthPipeline() : this.pipeline.withoutDepthPipeline();
            }
            VK12.vkCmdBindPipeline(this.commandBuffer, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, vkHandle);
            borealium$tracker().shouldBindPipeline(vkHandle, this.pipeline.pipelineLayout());
            // Fall through to vanilla pushDescriptors() so every binding (including sgvulkanite texel caches) is pushed.
            return;
        }

        RenderPassStateTracker tracker = borealium$tracker();
        List<BindGroupLayout.UniformDescription> descList = this.pipeline.uniforms();
        int count = descList.size();
        if (count == 0) {
            this.anyDescriptorDirty = false;
            tracker.markDescriptorsPushed();
            ci.cancel();
            return;
        }
        if (!tracker.hasDirtyDescriptors(count)) {
            this.anyDescriptorDirty = false;
            ci.cancel();
            return;
        }
        // If >64 bindings, or a TEXEL_BUFFER binding is dirty while fast texel push descriptors
        // are disabled (or sgvulkanite owns the view cache), let vanilla pushDescriptors() run.
        if (count > RenderPassStateTracker.MAX_TRACKED_BINDINGS
                || (tracker.hasDirtyTexelDescriptors(count)
                        && !VulkanFastPathConfig.isFastPushTexelBuffersEnabled())) {
            return;
        }

        long dirtyMask = tracker.dirtyBindingMask(count);
        int dirtyCount = Long.bitCount(dirtyMask);

        // Zero-allocation native command-stream fast path: encodes non-texel push descriptors
        // directly into the off-heap stream (even when dirtyCount == count!) with zero MemoryStack
        // allocations, zero JNI calls, and zero mid-pass stream flushes.
        NativeCommandStreamEncoder stream = borealium$commandStream();
        if (stream != null && stream.isActive() && stream.hasPushDescriptorSetSupport()
                && dirtyCount > 0 && dirtyCount <= NativeCommandStreamEncoder.MAX_PUSH_DESCRIPTORS) {
            int pktOff = stream.beginPushDescriptorSet(
                    this.commandBuffer,
                    VK10.VK_PIPELINE_BIND_POINT_GRAPHICS,
                    this.pipeline.pipelineLayout(),
                    0,
                    dirtyCount
            );
            if (pktOff >= 0) {
                int writeIdx = 0;
                long mask = dirtyMask;
                boolean valid = true;
                int uniformSize = this.uniforms.size();
                while (mask != 0L) {
                    int i = Long.numberOfTrailingZeros(mask);
                    mask &= mask - 1L;
                    if (i >= uniformSize) {
                        valid = false;
                        break;
                    }
                    BindGroupLayout.UniformDescription desc = descList.get(i);
                    Object val = this.uniforms.get(i);
                    if (val == null || desc == null) {
                        valid = false;
                        break;
                    }
                    UniformType type = desc.type();
                    if (type == UniformType.UNIFORM_BUFFER && val instanceof GpuBufferSlice slice
                            && slice.buffer() instanceof VulkanGpuBuffer vkBuf) {
                        DirectUmaUploads.markBound(vkBuf, borealium$currentSubmitIndex());
                        stream.writePushDescriptorBuffer(
                                pktOff,
                                writeIdx++,
                                i,
                                VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,
                                DirectUmaUploads.resolveVkBuffer(vkBuf),
                                DirectUmaUploads.resolveOffset(vkBuf, slice.offset()),
                                slice.length()
                        );
                    } else if (type == UniformType.COMBINED_IMAGE_SAMPLER && val instanceof TextureViewAndSampler tvs
                            && tvs.view() instanceof VulkanGpuTextureView vkView
                            && tvs.sampler() instanceof VulkanGpuSampler vkSampler) {
                        // RenderPearl keeps all Vulkan textures in VK_IMAGE_LAYOUT_GENERAL.
                        stream.writePushDescriptorImage(
                                pktOff,
                                writeIdx++,
                                i,
                                VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                                vkSampler.vkSampler(),
                                vkView.vkImageView(),
                                VK10.VK_IMAGE_LAYOUT_GENERAL
                        );
                    } else if (type == UniformType.TEXEL_BUFFER && val instanceof GpuBufferSlice slice
                            && slice.buffer() instanceof VulkanGpuBuffer vkBuf) {
                        DirectUmaUploads.markBound(vkBuf, borealium$currentSubmitIndex());
                        long viewHandle = FastPushDescriptorWriter.resolveTexelBufferView(
                                this.device, this.encoder, desc, slice, vkBuf);
                        if (viewHandle == 0L) {
                            valid = false;
                            break;
                        }
                        stream.writePushDescriptorTexelBuffer(
                                pktOff,
                                writeIdx++,
                                i,
                                VK10.VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER,
                                viewHandle
                        );
                    } else {
                        valid = false;
                        break;
                    }
                }
                if (valid && writeIdx == dirtyCount) {
                    stream.commitPushDescriptorSet(pktOff, dirtyCount);
                    this.anyDescriptorDirty = false;
                    tracker.markDescriptorsPushed();
                    ci.cancel();
                    return;
                }
                stream.abortPushDescriptorSet();
                return;
            }
        }

        if (dirtyCount >= count || !VulkanCoreDispatch.hasPushDescriptorSet(this.commandBuffer)) {
            // All bindings dirty anyway (or push descriptor entry point unavailable); let vanilla handle it cleanly.
            return;
        }

        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(dirtyCount, stack);
            long mask = dirtyMask;
            while (mask != 0L) {
                int i = Long.numberOfTrailingZeros(mask);
                mask &= mask - 1L;
                if (i >= this.uniforms.size()) {
                    return;
                }
                BindGroupLayout.UniformDescription desc = descList.get(i);
                Object val = this.uniforms.get(i);
                if (val == null) {
                    // Let vanilla throw its exact diagnostic exception.
                    return;
                }
                VkWriteDescriptorSet write = writes.get();
                write.sType$Default();
                write.dstBinding(i);
                write.dstArrayElement(0);
                write.descriptorCount(1);
                if (desc.type() == UniformType.UNIFORM_BUFFER && val instanceof GpuBufferSlice slice
                        && slice.buffer() instanceof VulkanGpuBuffer vkBuf) {
                    DirectUmaUploads.markBound(vkBuf, borealium$currentSubmitIndex());
                    VkDescriptorBufferInfo.Buffer bufInfo = VkDescriptorBufferInfo.calloc(1, stack);
                    bufInfo.buffer(DirectUmaUploads.resolveVkBuffer(vkBuf));
                    bufInfo.offset(DirectUmaUploads.resolveOffset(vkBuf, slice.offset()));
                    bufInfo.range(slice.length());
                    write.descriptorType(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER);
                    write.pBufferInfo(bufInfo);
                } else if (desc.type() == UniformType.COMBINED_IMAGE_SAMPLER && val instanceof TextureViewAndSampler tvs
                        && tvs.view() instanceof VulkanGpuTextureView vkView
                        && tvs.sampler() instanceof VulkanGpuSampler vkSampler) {
                    VkDescriptorImageInfo.Buffer imgInfo = VkDescriptorImageInfo.calloc(1, stack);
                    imgInfo.sampler(vkSampler.vkSampler());
                    imgInfo.imageView(vkView.vkImageView());
                    // RenderPearl keeps all Vulkan textures in VK_IMAGE_LAYOUT_GENERAL.
                    imgInfo.imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
                    write.descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
                    write.pImageInfo(imgInfo);
                } else if (desc.type() == UniformType.TEXEL_BUFFER && val instanceof GpuBufferSlice slice
                        && slice.buffer() instanceof VulkanGpuBuffer vkBuf) {
                    DirectUmaUploads.markBound(vkBuf, borealium$currentSubmitIndex());
                    long viewHandle = FastPushDescriptorWriter.resolveTexelBufferView(
                            this.device, this.encoder, desc, slice, vkBuf);
                    if (viewHandle == 0L) {
                        return;
                    }
                    write.descriptorType(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER);
                    write.pTexelBufferView(stack.longs(viewHandle));
                } else {
                    return;
                }
            }
            writes.flip();
            borealium$flushCommandStream();
            VulkanCoreDispatch.cmdPushDescriptorSet(
                    this.commandBuffer,
                    VK10.VK_PIPELINE_BIND_POINT_GRAPHICS,
                    this.pipeline.pipelineLayout(),
                    0,
                    writes
            );
        }
        this.anyDescriptorDirty = false;
        tracker.markDescriptorsPushed();
        ci.cancel();
    }

    @WrapOperation(
            method = "multiDraw(Ljava/nio/IntBuffer;III)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/EXTMultiDraw;nvkCmdDrawMultiEXT(Lorg/lwjgl/vulkan/VkCommandBuffer;IJIII)V"
            ),
            require = 0
    )
    private void borealium$streamDrawMultiExt(
            VkCommandBuffer cb,
            int drawCount,
            long pVertexInfo,
            int instanceCount,
            int firstInstance,
            int stride,
            Operation<Void> original
    ) {
        NativeCommandStreamEncoder stream = borealium$commandStream();
        if (stream != null && stream.encodeDrawMultiEXT(
                cb, drawCount, pVertexInfo, instanceCount, firstInstance, stride)) {
            return;
        }
        original.call(cb, drawCount, pVertexInfo, instanceCount, firstInstance, stride);
    }

    @WrapOperation(
            method = "multiDrawIndexed(Ljava/nio/IntBuffer;III)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/EXTMultiDraw;nvkCmdDrawMultiIndexedEXT(Lorg/lwjgl/vulkan/VkCommandBuffer;IJIIIJ)V"
            ),
            require = 0
    )
    private void borealium$streamDrawMultiIndexedExt(
            VkCommandBuffer cb,
            int drawCount,
            long pIndexInfo,
            int instanceCount,
            int firstInstance,
            int stride,
            long pVertexOffset,
            Operation<Void> original
    ) {
        NativeCommandStreamEncoder stream = borealium$commandStream();
        if (stream != null && stream.encodeDrawMultiIndexedEXT(
                cb, drawCount, pIndexInfo, instanceCount, firstInstance, stride, pVertexOffset)) {
            return;
        }
        original.call(cb, drawCount, pIndexInfo, instanceCount, firstInstance, stride, pVertexOffset);
    }

    @Inject(method = "pushDescriptors()V", at = @At("RETURN"))
    private void borealium$afterVanillaPushDescriptors(CallbackInfo ci) {
        if (!this.anyDescriptorDirty) {
            borealium$tracker().markDescriptorsPushed();
            borealium$externalInvalidation = false;
        }
    }

    @Inject(
            method = {
                    "draw(IIII)V",
                    "drawIndexed(IIIII)V",
                    "drawIndirect(Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;I)V",
                    "drawIndexedIndirect(Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;I)V",
                    "multiDraw(Ljava/nio/IntBuffer;III)V",
                    "multiDraw(Ljava/nio/IntBuffer;Ljava/nio/IntBuffer;I)V",
                    "multiDrawIndexed(Ljava/nio/IntBuffer;III)V",
                    "multiDrawIndexed(Lorg/lwjgl/PointerBuffer;Ljava/nio/IntBuffer;Ljava/nio/IntBuffer;I)V"
            },
            at = @At("RETURN"),
            require = 0
    )
    private void borealium$detectExternalDrawMutation(CallbackInfo ci) {
        // pushDescriptors() clears anyDescriptorDirty before drawing; if it is true on return,
        // an external @WrapOperation (such as sgvulkanite) intercepted the draw and mutated raw Vulkan state.
        if (this.anyDescriptorDirty) {
            borealium$invalidateTrackedState();
        }
    }
}
