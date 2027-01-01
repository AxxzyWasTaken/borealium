package org.aurora.borealium.mixin.p2vk;

import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import org.aurora.borealium.vk2.GuiDrawVk2Access;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Exposes the {@link RenderPipeline} of package-private {@code GuiRenderer$Draw}
 * to {@link GuiRendererDepthMixin} without reflection.
 */
@Mixin(targets = "net.minecraft.client.gui.render.GuiRenderer$Draw", remap = false)
public abstract class GuiRendererDrawVk2Mixin implements GuiDrawVk2Access {
    @Shadow
    @Final
    private RenderPipeline pipeline;

    @Override
    public RenderPipeline vk2$pipeline() {
        return this.pipeline;
    }
}
