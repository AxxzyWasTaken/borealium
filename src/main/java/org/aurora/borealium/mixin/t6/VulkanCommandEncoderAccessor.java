package org.aurora.borealium.mixin.t6;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPass;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(value = VulkanCommandEncoder.class, remap = false)
public interface VulkanCommandEncoderAccessor {
    @Accessor("currentRenderPass")
    VulkanRenderPass borealium$getCurrentRenderPass();

    @Invoker("commandBuffer")
    VkCommandBuffer borealium$commandBuffer();
}
