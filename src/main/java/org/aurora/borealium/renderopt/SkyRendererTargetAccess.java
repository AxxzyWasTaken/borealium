package org.aurora.borealium.renderopt;

import com.mojang.blaze3d.pipeline.RenderTarget;

/**
 * Zero-reflection accessor implemented by {@code SkyRendererDeferredMixin} so
 * {@link DeferredSkyController} can verify {@code SkyRenderer.renderTarget == mainRenderTarget}.
 */
public interface SkyRendererTargetAccess {
    RenderTarget renderopt$getSkyRenderTarget();
}
