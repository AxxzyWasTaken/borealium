package org.aurora.borealium.mixin.p2shader;

import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import org.aurora.borealium.gpudriven.GpuDrivenCaps;
import org.aurora.borealium.renderopt.TileLocalOitCaps;
import org.aurora.borealium.shader2.Shader2Caps;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Set;

/**
 * Requests optional Vulkan feature sets ({@code shaderFloat16}, {@code drawIndirectCount}, and
 * {@code VK_KHR_dynamic_rendering_local_read} / {@code dynamicRenderingLocalRead}) during
 * RenderPearl Vulkan device creation only when each feature is enabled and permitted for the
 * active mod stack.
 */
@Mixin(value = VulkanFeatureSets.class, remap = false)
public abstract class VulkanFeatureSetsMixin {
    @Inject(method = "optionalFeatureSets", at = @At("RETURN"), cancellable = true)
    private static void borealium$appendShaderFloat16FeatureSet(CallbackInfoReturnable<Set<FeatureSet>> cir) {
        boolean requestFp16 = Shader2Caps.shouldRequestShaderFloat16FeatureSet();
        boolean requestLocalRead = TileLocalOitCaps.shouldRequestFeatureSet();
        boolean requestDic = GpuDrivenCaps.shouldRequestDrawIndirectCountFeatureSet();
        if (!requestFp16 && !requestLocalRead && !requestDic) {
            return;
        }
        Set<FeatureSet> base = cir.getReturnValue();
        ObjectOpenHashSet<FeatureSet> extended = base != null
            ? new ObjectOpenHashSet<>(base)
            : new ObjectOpenHashSet<>();
        if (requestFp16) {
            extended.add(Shader2Caps.shaderFloat16FeatureSet());
        }
        if (requestLocalRead) {
            extended.add(TileLocalOitCaps.dynamicRenderingLocalReadFeatureSet());
        }
        if (requestDic) {
            extended.add(GpuDrivenCaps.drawIndirectCountFeatureSet());
        }
        cir.setReturnValue(extended);
    }
}
