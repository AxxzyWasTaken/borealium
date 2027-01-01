package org.aurora.borealium.renderopt;

import com.mojang.renderpearl.api.pipeline.RenderPipeline;

/**
 * Duck interface implemented on {@code net.minecraft.client.gui.render.GuiRenderer$Draw}
 * so {@code GuiRendererDepthOptMixin} can inspect each draw's {@link RenderPipeline}
 * independently of {@code p2vk} (which is disabled under Polydium).
 */
public interface RenderOptGuiDrawAccess {
    RenderPipeline renderopt$pipeline();
}
