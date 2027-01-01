package org.aurora.borealium.renderopt;

import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;

/**
 * Drop-in replacement {@link GuiElementRenderState} that composites Gnetum's cached HUD FBO using
 * only the disjoint occupied 32x32-pixel merged quads rather than a full-screen quad/triangle.
 *
 * <p>Uses Gnetum's exact {@code QUAD_FAST_BLIT} or {@code QUAD_BLIT} pipeline, exact
 * {@link TextureSetup} (same FBO texture view and {@code NEAREST} sampler), exact blend state, and
 * bit-identical vertex/UV winding ({@code v = 1.0f - y / fbHeight}) matching
 * {@code me.decce.gnetum.FramebufferBlitter$TiledRenderState.quad}.</p>
 */
public final class GnetumSparseCompositeState implements GuiElementRenderState {
    private final RenderPipeline pipeline;
    private final TextureSetup textureSetup;
    private final ScreenRectangle scissorArea;
    private final ScreenRectangle bounds;
    private final GnetumTileGrid.PixelRect[] rects;
    private final int fbWidth;
    private final int fbHeight;
    private final float orthoWidth;
    private final float orthoHeight;

    public GnetumSparseCompositeState(
            RenderPipeline pipeline,
            TextureSetup textureSetup,
            ScreenRectangle scissorArea,
            ScreenRectangle bounds,
            GnetumTileGrid.PixelRect[] rects,
            int fbWidth,
            int fbHeight,
            float orthoWidth,
            float orthoHeight) {
        this.pipeline = pipeline;
        this.textureSetup = textureSetup;
        this.scissorArea = scissorArea;
        this.bounds = bounds;
        this.rects = rects;
        this.fbWidth = fbWidth;
        this.fbHeight = fbHeight;
        this.orthoWidth = orthoWidth;
        this.orthoHeight = orthoHeight;
    }

    @Override
    public void buildVertices(VertexConsumer consumer) {
        for (int i = 0; i < rects.length; i++) {
            GnetumTileGrid.PixelRect r = rects[i];
            float u0 = r.u0(fbWidth);
            float u1 = r.u1(fbWidth);
            float v0 = r.v0(fbHeight);
            float v1 = r.v1(fbHeight);
            float gx0 = u0 * orthoWidth;
            float gx1 = u1 * orthoWidth;
            float gy0 = r.guiY0(fbHeight, orthoHeight);
            float gy1 = r.guiY1(fbHeight, orthoHeight);

            consumer.addVertex(gx0, gy0, 0.0f).setUv(u0, v0);
            consumer.addVertex(gx0, gy1, 0.0f).setUv(u0, v1);
            consumer.addVertex(gx1, gy1, 0.0f).setUv(u1, v1);
            consumer.addVertex(gx1, gy0, 0.0f).setUv(u1, v0);
        }
    }

    @Override
    public RenderPipeline pipeline() {
        return pipeline;
    }

    @Override
    public TextureSetup textureSetup() {
        return textureSetup;
    }

    @Override
    public ScreenRectangle scissorArea() {
        return scissorArea;
    }

    @Override
    public ScreenRectangle bounds() {
        return bounds;
    }

    public GnetumTileGrid.PixelRect[] rects() {
        return rects;
    }

    public int fbWidth() {
        return fbWidth;
    }

    public int fbHeight() {
        return fbHeight;
    }

    public float orthoWidth() {
        return orthoWidth;
    }

    public float orthoHeight() {
        return orthoHeight;
    }
}
