package org.aurora.borealium.mixin.renderopt;

import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import org.aurora.borealium.renderopt.RenderOptGuiDrawAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Exposes {@code GuiRenderer$Draw.pipeline} to {@link GuiRendererDepthOptMixin} independently
 * of {@code p2vk} (which is disabled under Polydium).
 */
@Mixin(targets = "net.minecraft.client.gui.render.GuiRenderer$Draw", remap = false)
public abstract class GuiRendererDrawAccessMixin implements RenderOptGuiDrawAccess {

    @Shadow
    @Final
    private RenderPipeline pipeline;

    @Override
    public RenderPipeline renderopt$pipeline() {
        return this.pipeline;
    }
}
