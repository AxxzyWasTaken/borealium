package org.aurora.borealium.renderopt;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;

/**
 * Duck interface on {@code CloudRenderer} exposing whether prepared cloud geometry is non-empty
 * ({@code this.texture != null && this.quadCount > 0}) and allowing direct pipeline draws into an
 * open {@link RenderPass} without duplicating UBO/UTB/index-buffer setup.
 */
public interface CloudRendererOitAccess {
    boolean renderopt$hasRenderableClouds();

    void renderopt$drawWithPipeline(RenderPass pass, RenderPipeline pipeline);
}
