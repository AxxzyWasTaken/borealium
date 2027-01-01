package org.aurora.borealium.mixin.p2vk;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanTransientMemory;
import org.aurora.borealium.vk2.VulkanCommandEncoderVk2Access;
import org.aurora.borealium.vk2.VulkanDeviceVk2Access;
import org.aurora.borealium.vk2.VulkanFastPathConfig;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Eliminates empty transient command-buffer allocation, begin, execute, and end
 * per submit on UMA systems (such as Apple Silicon) where
 * {@code useDeviceMemoryForMappedGpuStaging} is {@code true} and no staging-to-GPU
 * copy commands are ever recorded into the transient CB.
 */
@Mixin(value = VulkanTransientMemory.class, remap = false)
public abstract class VulkanTransientMemoryVk2Mixin {
    @Shadow
    @Final
    private VulkanDevice device;

    @Shadow
    @Final
    private VulkanCommandEncoder encoder;

    @Shadow
    @Final
    private boolean useDeviceMemoryForMappedGpuStaging;

    @Shadow
    private long submitIndex;

    @Shadow
    private VkCommandBuffer commandBuffer;

    @WrapOperation(
            method = "beginSubmit",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanCommandEncoder;allocateAndBeginTransientCommandBuffer()Lorg/lwjgl/vulkan/VkCommandBuffer;"
            ),
            require = 0
    )
    private VkCommandBuffer borealium$skipUmaEmptyTransientCbAlloc(
            VulkanCommandEncoder instance,
            Operation<VkCommandBuffer> original) {
        if (VulkanFastPathConfig.isSkipEmptyUmaTransientCbEnabled()
                && this.useDeviceMemoryForMappedGpuStaging) {
            return null;
        }
        return original.call(instance);
    }

    @WrapOperation(
            method = "beginSubmit",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanCommandEncoder;execute(Lorg/lwjgl/vulkan/VkCommandBuffer;)V"
            ),
            require = 0
    )
    private void borealium$skipUmaEmptyTransientCbExecute(
            VulkanCommandEncoder instance,
            VkCommandBuffer cb,
            Operation<Void> original) {
        if (cb == null) {
            if (VulkanFastPathConfig.statsEnabled) {
                VulkanFastPathConfig.STAT_UMA_EMPTY_TRANSIENT_CBS_SKIPPED.incrementAndGet();
            }
            return;
        }
        original.call(instance, cb);
    }

    @Inject(
            method = "endSubmit",
            at = @At(
                    value = "FIELD",
                    target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanTransientMemory;$assertionsDisabled:Z"
            ),
            cancellable = true,
            require = 0
    )
    private void borealium$skipUmaEmptyTransientCbEnd(CallbackInfo ci) {
        if (this.commandBuffer == null) {
            this.submitIndex++;
            ci.cancel();
        }
    }

    /**
     * Defensive safety net: if {@code recordGpuMappedCopy} ever reaches past the
     * {@code cpu == gpu} fast-return while the transient CB was lazily skipped,
     * allocate and queue the transient CB on demand before recording the copy.
     */
    @Inject(
            method = "recordGpuMappedCopy",
            at = @At(
                    value = "FIELD",
                    target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanTransientMemory;$assertionsDisabled:Z"
            ),
            require = 0
    )
    private void borealium$ensureTransientCbIfCopyNeeded(CallbackInfo ci) {
        if (this.commandBuffer == null) {
            this.commandBuffer = this.encoder.allocateAndBeginTransientCommandBuffer();
            if ((Object) this.encoder instanceof VulkanCommandEncoderVk2Access access) {
                access.vk2$executeTransientFirst(this.commandBuffer);
            } else {
                this.encoder.execute(this.commandBuffer);
            }
        }
    }

    /**
     * Invalidate any cached texel-buffer {@code VkBufferView} handles pointing to a transient
     * {@code VkBuffer} immediately before {@code Vma.vmaDestroyBuffer} frees it.
     */
    @WrapOperation(
            method = "freeVulkanBlock",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/util/vma/Vma;vmaDestroyBuffer(JJJ)V"
            ),
            require = 0
    )
    private void borealium$invalidateTransientBufferViews(
            long allocator,
            long vkBuffer,
            long vmaAllocation,
            Operation<Void> original) {
        if (vkBuffer != 0L && this.device instanceof VulkanDeviceVk2Access access) {
            access.vk2$invalidateBufferViews(vkBuffer);
        }
        original.call(allocator, vkBuffer, vmaAllocation);
    }
}
