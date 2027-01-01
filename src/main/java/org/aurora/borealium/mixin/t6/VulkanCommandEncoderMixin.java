package org.aurora.borealium.mixin.t6;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import org.aurora.borealium.vk.VulkanHiZController;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = VulkanCommandEncoder.class, remap = false)
public final class VulkanCommandEncoderMixin {
    @Inject(method = "submit", at = @At("TAIL"), require = 0)
    private void borealium$onSubmitTail(CallbackInfo ci) {
        VulkanHiZController.onQueueSubmitted((VulkanCommandEncoder) (Object) this);
    }
}
