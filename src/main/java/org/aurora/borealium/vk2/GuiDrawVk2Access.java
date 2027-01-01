package org.aurora.borealium.vk2;

import com.mojang.renderpearl.api.pipeline.RenderPipeline;

/**
 * Duck-interface implemented by package-private {@code GuiRenderer$Draw} via Mixin
 * so {@code GuiRendererDepthMixin} can inspect each draw's {@link RenderPipeline}
 * without reflection.
 */
public interface GuiDrawVk2Access {
    RenderPipeline vk2$pipeline();
}
