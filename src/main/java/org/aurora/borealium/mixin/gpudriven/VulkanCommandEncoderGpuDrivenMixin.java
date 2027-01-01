package org.aurora.borealium.mixin.gpudriven;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPass;
import org.aurora.borealium.gpudriven.GpuDrivenRenderPassAccess;
import org.aurora.borealium.gpudriven.VulkanCommandEncoderGpuDrivenAccess;
import org.aurora.borealium.vk2.VulkanCommandEncoderVk2Access;
import org.aurora.borealium.vk2.VulkanCoreDispatch;
import org.joml.Vector4fc;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkMemoryBarrier2;
import org.lwjgl.vulkan.VkRect2D;
import org.lwjgl.vulkan.VkRenderingAttachmentInfo;
import org.lwjgl.vulkan.VkRenderingInfo;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;

/**
 * Exposes RenderPearl's {@link VulkanCommandEncoder} active command buffer, owning device,
 * timeline submit-semaphore indices, active render-pass depth texture, and dynamic-rendering
 * suspend/resume to Borealium's zero-readback two-phase GPU-driven terrain pipeline.
 */
@Mixin(value = VulkanCommandEncoder.class, remap = false)
public abstract class VulkanCommandEncoderGpuDrivenMixin implements VulkanCommandEncoderGpuDrivenAccess {
    @Shadow
    @Final
    private VulkanDevice device;

    @Shadow
    @Final
    private long submitSemaphore;

    @Shadow
    private long currentSubmitIndex;

    @Shadow
    private long completedSubmitIndex;

    @Shadow
    private VulkanRenderPass currentRenderPass;

    @Shadow
    private VkCommandBuffer commandBuffer() {
        throw new AssertionError();
    }

    @Unique
    private long gpudriven$lastSubmittedIndex;

    @Unique
    private VulkanGpuTextureView[] gpudriven$activeColorViews = new VulkanGpuTextureView[8];

    @Unique
    private int gpudriven$activeColorCount;

    @Unique
    private VulkanGpuTextureView gpudriven$activeDepthView;

    @Unique
    private VulkanGpuTexture gpudriven$activeDepthTex;

    @Unique
    private RenderPass.RenderArea gpudriven$activeRenderArea;

    @Unique
    private boolean gpudriven$renderingSuspended;

    @Unique
    private void gpudriven$clearActivePassSnapshot() {
        if (this.gpudriven$activeColorCount > 0) {
            Arrays.fill(this.gpudriven$activeColorViews, 0, this.gpudriven$activeColorCount, null);
        }
        this.gpudriven$activeColorCount = 0;
        this.gpudriven$activeDepthView = null;
        this.gpudriven$activeDepthTex = null;
        this.gpudriven$activeRenderArea = null;
        this.gpudriven$renderingSuspended = false;
    }

    @Inject(
            method = "submit",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanQueue$Submission;close()V",
                    shift = At.Shift.AFTER
            ),
            require = 0
    )
    private void gpudriven$recordSubmittedTimelineIndex(CallbackInfo ci) {
        this.gpudriven$lastSubmittedIndex = this.currentSubmitIndex;
    }

    @Inject(method = "createRenderPass", at = @At("HEAD"), require = 0)
    private void gpudriven$snapshotActiveAttachments(
            RenderPassDescriptor descriptor,
            CallbackInfoReturnable<RenderPassBackend> cir
    ) {
        gpudriven$clearActivePassSnapshot();
        if (descriptor == null) {
            return;
        }
        this.gpudriven$activeRenderArea = descriptor.renderArea();
        List<RenderPassDescriptor.Attachment<Optional<Vector4fc>>> colorList = descriptor.colorAttachments();
        if (colorList != null) {
            int colorCount = colorList.size();
            if (colorCount > this.gpudriven$activeColorViews.length) {
                this.gpudriven$activeColorViews = new VulkanGpuTextureView[Math.max(colorCount, this.gpudriven$activeColorViews.length * 2)];
            }
            this.gpudriven$activeColorCount = colorCount;
            for (int i = 0; i < colorCount; i++) {
                RenderPassDescriptor.Attachment<Optional<Vector4fc>> att = colorList.get(i);
                if (att != null && att.textureView() instanceof VulkanGpuTextureView vkView) {
                    this.gpudriven$activeColorViews[i] = vkView;
                } else {
                    this.gpudriven$activeColorViews[i] = null;
                }
            }
        }
        RenderPassDescriptor.Attachment<OptionalDouble> depthAtt = descriptor.depthAttachment();
        if (depthAtt != null && depthAtt.textureView() instanceof VulkanGpuTextureView vkDepthView) {
            this.gpudriven$activeDepthView = vkDepthView;
            this.gpudriven$activeDepthTex = vkDepthView.texture();
        }
    }

    @Inject(method = "submitRenderPass", at = @At("RETURN"), require = 0)
    private void gpudriven$clearSnapshotOnSubmitRenderPass(CallbackInfo ci) {
        gpudriven$clearActivePassSnapshot();
    }

    @Inject(method = "destroy", at = @At("HEAD"), require = 0)
    private void gpudriven$clearSnapshotOnDestroy(CallbackInfo ci) {
        gpudriven$clearActivePassSnapshot();
    }

    @Override
    public VulkanDevice gpudriven$device() {
        return this.device;
    }

    @Override
    public long gpudriven$submitSemaphore() {
        return this.submitSemaphore;
    }

    @Override
    public long gpudriven$currentSubmitIndex() {
        return this.currentSubmitIndex;
    }

    @Override
    public long gpudriven$completedSubmitIndex() {
        return this.completedSubmitIndex;
    }

    @Override
    public long gpudriven$lastSubmittedIndex() {
        return this.gpudriven$lastSubmittedIndex;
    }

    @Override
    public boolean gpudriven$isInRenderPass() {
        return this.currentRenderPass != null;
    }

    @Override
    public VkCommandBuffer gpudriven$commandBuffer() {
        return this.commandBuffer();
    }

    @Override
    public VulkanGpuTexture gpudriven$activeDepthTexture() {
        return this.gpudriven$activeDepthTex;
    }

    @Override
    public boolean gpudriven$suspendDynamicRendering() {
        if (this.gpudriven$renderingSuspended
                || this.currentRenderPass == null
                || this.gpudriven$activeRenderArea == null) {
            return false;
        }
        VkCommandBuffer cb = this.commandBuffer();
        if (cb == null || !VulkanCoreDispatch.hasDynamicRendering(cb)) {
            return false;
        }
        if ((Object) this instanceof VulkanCommandEncoderVk2Access vk2) {
            vk2.vk2$flushCommandStream();
        }
        VulkanCoreDispatch.cmdEndRendering(cb);
        this.gpudriven$renderingSuspended = true;
        return true;
    }

    @Unique
    private static final long GPUDRIVEN$ATTACHMENT_STAGES =
            VK13.VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT
                    | VK13.VK_PIPELINE_STAGE_2_EARLY_FRAGMENT_TESTS_BIT
                    | VK13.VK_PIPELINE_STAGE_2_LATE_FRAGMENT_TESTS_BIT;

    @Unique
    private static final long GPUDRIVEN$ATTACHMENT_WRITES =
            VK13.VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT
                    | VK13.VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT;

    @Unique
    private static final long GPUDRIVEN$ATTACHMENT_RW =
            VK13.VK_ACCESS_2_COLOR_ATTACHMENT_READ_BIT
                    | VK13.VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT
                    | VK13.VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_READ_BIT
                    | VK13.VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT;

    @Override
    public void gpudriven$resumeDynamicRendering() {
        if (!this.gpudriven$renderingSuspended) {
            return;
        }
        this.gpudriven$renderingSuspended = false;
        VkCommandBuffer cb = this.commandBuffer();
        if (cb == null || this.gpudriven$activeRenderArea == null || !VulkanCoreDispatch.hasDynamicRendering(cb)) {
            return;
        }
        if ((Object) this instanceof VulkanCommandEncoderVk2Access vk2) {
            vk2.vk2$flushCommandStream();
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            // Rasterization order does not carry across separate dynamic-rendering instances.
            // Always synchronize Phase 1 color and depth writes before LOAD_OP_LOAD + Phase 2 /
            // entity draws on both the success and native-failure paths.
            VkMemoryBarrier2.Buffer attBarrier = VkMemoryBarrier2.calloc(1, stack);
            attBarrier.sType$Default();
            attBarrier.srcStageMask(GPUDRIVEN$ATTACHMENT_STAGES);
            attBarrier.srcAccessMask(GPUDRIVEN$ATTACHMENT_WRITES);
            attBarrier.dstStageMask(GPUDRIVEN$ATTACHMENT_STAGES);
            attBarrier.dstAccessMask(GPUDRIVEN$ATTACHMENT_RW);

            VkDependencyInfo dep = VkDependencyInfo.calloc(stack).sType$Default();
            dep.pMemoryBarriers(attBarrier);
            VulkanCoreDispatch.cmdPipelineBarrier2(cb, dep);

            VkRect2D renderArea = VkRect2D.calloc(stack);
            renderArea.offset().set(this.gpudriven$activeRenderArea.x(), this.gpudriven$activeRenderArea.y());
            renderArea.extent().set(this.gpudriven$activeRenderArea.width(), this.gpudriven$activeRenderArea.height());

            VkRenderingAttachmentInfo.Buffer colorAtts =
                    VkRenderingAttachmentInfo.calloc(this.gpudriven$activeColorCount, stack);
            for (int i = 0; i < this.gpudriven$activeColorCount; i++) {
                colorAtts.position(i).sType$Default();
                VulkanGpuTextureView view = this.gpudriven$activeColorViews[i];
                if (view != null) {
                    colorAtts.imageView(view.vkImageView());
                    colorAtts.imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
                    colorAtts.loadOp(VK12.VK_ATTACHMENT_LOAD_OP_LOAD);
                    colorAtts.storeOp(VK12.VK_ATTACHMENT_STORE_OP_STORE);
                } else {
                    colorAtts.imageView(0L);
                    colorAtts.imageLayout(VK12.VK_IMAGE_LAYOUT_UNDEFINED);
                    colorAtts.loadOp(VK12.VK_ATTACHMENT_LOAD_OP_DONT_CARE);
                    colorAtts.storeOp(VK12.VK_ATTACHMENT_STORE_OP_DONT_CARE);
                }
            }
            colorAtts.position(0);

            VkRenderingInfo info = VkRenderingInfo.calloc(stack).sType$Default();
            info.renderArea(renderArea);
            info.layerCount(1);
            info.viewMask(0);
            info.pColorAttachments(colorAtts);

            if (this.gpudriven$activeDepthView != null) {
                VkRenderingAttachmentInfo depthAtt = VkRenderingAttachmentInfo.calloc(stack).sType$Default();
                depthAtt.imageView(this.gpudriven$activeDepthView.vkImageView());
                depthAtt.imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
                depthAtt.loadOp(VK12.VK_ATTACHMENT_LOAD_OP_LOAD);
                depthAtt.storeOp(VK12.VK_ATTACHMENT_STORE_OP_STORE);
                info.pDepthAttachment(depthAtt);
            }

            VulkanCoreDispatch.cmdBeginRendering(cb, info);
        }
        if ((Object) this.currentRenderPass instanceof GpuDrivenRenderPassAccess rpAccess) {
            rpAccess.borealium$restoreViewportScissorAndInvalidate();
        }
    }
}
