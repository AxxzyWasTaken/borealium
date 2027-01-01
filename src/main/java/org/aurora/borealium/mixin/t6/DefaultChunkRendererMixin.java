package org.aurora.borealium.mixin.t6;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import net.caffeinemc.mods.sodium.client.render.chunk.DefaultChunkRenderer;
import org.aurora.borealium.vk.VulkanHiZController;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(value = DefaultChunkRenderer.class, remap = false)
public final class DefaultChunkRendererMixin {
    @ModifyExpressionValue(
        method = "fillCommandBuffer",
        at = @At(
            value = "INVOKE",
            target = "Lnet/caffeinemc/mods/sodium/client/render/chunk/data/SectionRenderDataUnsafe;getSliceMask(J)I"
        ),
        require = 0
    )
    private static int borealium$filterHiZSectionMask(
            int originalMask,
            @Local(index = 15) int sectionX,
            @Local(index = 16) int sectionY,
            @Local(index = 17) int sectionZ) {
        if (originalMask == 0 || !VulkanHiZController.isActive()) {
            return originalMask;
        }
        VulkanHiZController.registerSection(sectionX, sectionY, sectionZ);
        if (!VulkanHiZController.isSectionVisible(sectionX, sectionY, sectionZ)) {
            return 0;
        }
        return originalMask;
    }
}
