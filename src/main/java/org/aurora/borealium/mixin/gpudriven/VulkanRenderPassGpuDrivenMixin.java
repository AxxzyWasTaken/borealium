package org.aurora.borealium.mixin.gpudriven;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPass;
import com.mojang.renderpearl.backend.vulkan.checkpoints.CheckpointExtension;
import org.aurora.borealium.gpudriven.GpuDrivenRenderPassAccess;
import org.aurora.borealium.uma2.RenderPassInvalidationBridge;
import org.aurora.borealium.vk2.NativeCommandStreamEncoder;
import org.aurora.borealium.vk2.VulkanCommandEncoderVk2Access;
import org.aurora.borealium.vk2.VulkanCoreDispatch;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkRect2D;
import org.lwjgl.vulkan.VkViewport;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.Supplier;

/**
 * Adds core Vulkan 1.2 {@code vkCmdDrawIndexedIndirectCount} recording to RenderPearl's
 * {@link VulkanRenderPass}, tracks active scissor state across dynamic-rendering suspend/resume,
 * and restores dynamic viewport/scissor plus invalidates tracked pipeline/descriptor state on
 * resume so {@code p2uma} / {@code p2vk} stay 100% synchronized.
 */
@Mixin(value = VulkanRenderPass.class, remap = false, priority = 950)
public abstract class VulkanRenderPassGpuDrivenMixin implements GpuDrivenRenderPassAccess {
    @Shadow
    @Final
    private VulkanCommandEncoder encoder;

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
    private boolean anyDescriptorDirty;

    @Shadow
    private void pushDescriptors() {
        throw new AssertionError();
    }

    @Shadow
    private VkCommandBuffer commandBuffer() {
        throw new AssertionError();
    }

    @Unique
    private int gpudriven$scissorX;

    @Unique
    private int gpudriven$scissorY;

    @Unique
    private int gpudriven$scissorW;

    @Unique
    private int gpudriven$scissorH;

    @Inject(
            method = "<init>(Lcom/mojang/renderpearl/backend/vulkan/VulkanDevice;Lcom/mojang/renderpearl/backend/vulkan/VulkanCommandEncoder;Lorg/lwjgl/vulkan/VkCommandBuffer;Lcom/mojang/renderpearl/backend/vulkan/checkpoints/CheckpointExtension$CheckpointStorage;Lcom/mojang/renderpearl/api/commands/RenderPass$RenderArea;IIZLjava/util/function/Supplier;)V",
            at = @At("RETURN"),
            require = 0
    )
    private void gpudriven$initScissorState(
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
        if (area != null) {
            this.gpudriven$scissorX = area.x();
            this.gpudriven$scissorY = area.y();
            this.gpudriven$scissorW = area.width();
            this.gpudriven$scissorH = area.height();
        } else {
            this.gpudriven$scissorX = 0;
            this.gpudriven$scissorY = 0;
            this.gpudriven$scissorW = width;
            this.gpudriven$scissorH = height;
        }
    }

    @Inject(method = "enableScissor(IIII)V", at = @At("HEAD"), require = 0)
    private void gpudriven$trackEnableScissor(int x, int y, int width, int height, CallbackInfo ci) {
        this.gpudriven$scissorX = x;
        this.gpudriven$scissorY = y;
        this.gpudriven$scissorW = width;
        this.gpudriven$scissorH = height;
    }

    @Inject(method = "disableScissor()V", at = @At("HEAD"), require = 0)
    private void gpudriven$trackDisableScissor(CallbackInfo ci) {
        if (this.renderArea != null) {
            this.gpudriven$scissorX = this.renderArea.x();
            this.gpudriven$scissorY = this.renderArea.y();
            this.gpudriven$scissorW = this.renderArea.width();
            this.gpudriven$scissorH = this.renderArea.height();
        } else {
            this.gpudriven$scissorX = 0;
            this.gpudriven$scissorY = 0;
            this.gpudriven$scissorW = this.outputWidth;
            this.gpudriven$scissorH = this.outputHeight;
        }
    }

    @Override
    public void borealium$drawIndexedIndirectCount(
            long indirectBuffer,
            long indirectOffset,
            long countBuffer,
            long countOffset,
            int maxDrawCount,
            int stride
    ) {
        if (this.anyDescriptorDirty) {
            this.pushDescriptors();
        }
        VkCommandBuffer cb = this.commandBuffer();
        if (this.encoder instanceof VulkanCommandEncoderVk2Access vk2) {
            NativeCommandStreamEncoder stream = vk2.vk2$commandStream();
            if (stream != null && stream.encodeDrawIndexedIndirectCount(
                    cb,
                    indirectBuffer,
                    indirectOffset,
                    countBuffer,
                    countOffset,
                    maxDrawCount,
                    stride)) {
                return;
            }
            vk2.vk2$flushCommandStream();
        }
        VulkanCoreDispatch.cmdDrawIndexedIndirectCount(
                cb,
                indirectBuffer,
                indirectOffset,
                countBuffer,
                countOffset,
                maxDrawCount,
                stride
        );
    }

    @Override
    public void borealium$restoreViewportScissorAndInvalidate() {
        if (this.encoder instanceof VulkanCommandEncoderVk2Access vk2) {
            vk2.vk2$flushCommandStream();
        }
        VkCommandBuffer cb = this.commandBuffer();
        if (cb != null) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkViewport.Buffer viewport = VkViewport.calloc(1, stack);
                viewport.x(0.0f);
                viewport.y(0.0f);
                viewport.width((float) this.outputWidth);
                viewport.height((float) this.outputHeight);
                viewport.minDepth(0.0f);
                viewport.maxDepth(1.0f);
                VK12.vkCmdSetViewport(cb, 0, viewport);

                VkRect2D.Buffer scissor = VkRect2D.calloc(1, stack);
                scissor.offset().set(this.gpudriven$scissorX, this.gpudriven$scissorY);
                scissor.extent().set(this.gpudriven$scissorW, this.gpudriven$scissorH);
                VK12.vkCmdSetScissor(cb, 0, scissor);
            }
        }
        this.anyDescriptorDirty = true;
        if ((Object) this instanceof RenderPassInvalidationBridge bridge) {
            bridge.borealium$invalidateTrackedState();
        }
    }
}
