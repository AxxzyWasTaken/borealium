package org.aurora.borealium.mixin.renderopt;

import com.mojang.blaze3d.pipeline.RenderTarget;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Direct field accessor for {@link GameRenderer#mainRenderTarget} so Wave 9B-2 can inspect the
 * currently bound target without invoking {@code GameRenderer.mainRenderTarget()} (which triggers
 * Gnetum's {@code onMainRenderTargetAccess} full-screen tile-mask invalidation).
 */
@Mixin(value = GameRenderer.class, remap = false)
public interface GameRendererMainTargetFieldAccessor {
    @Accessor("mainRenderTarget")
    RenderTarget borealium$getMainRenderTargetField();
}
