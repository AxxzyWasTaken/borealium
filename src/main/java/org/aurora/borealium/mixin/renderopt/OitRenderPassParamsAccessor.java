package org.aurora.borealium.mixin.renderopt;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.client.renderer.oit.OitRenderPassProvider;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Accessor exposing {@code OitRenderPassProvider.Parameters.depthBoundsTargetView} so OIT cloud
 * depth-bounds passes can inspect the live bound color-attachment format directly.
 */
@Mixin(value = OitRenderPassProvider.Parameters.class, remap = false)
public interface OitRenderPassParamsAccessor {
    @Accessor("depthBoundsTargetView")
    GpuTextureView borealium$depthBoundsTargetView();
}
