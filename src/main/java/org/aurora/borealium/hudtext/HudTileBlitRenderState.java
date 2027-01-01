package org.aurora.borealium.hudtext;

import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import org.joml.Matrix3x2f;
import org.joml.Matrix3x2fc;

/**
 * Exact float-coordinate {@link GuiElementRenderState} for compositing a single merged
 * {@code 16×16}-aligned tile from the premultiplied-alpha offscreen HUD texture onto the
 * swapchain render target.
 *
 * <p>Uses exact floating-point GUI coordinates ({@code px / guiScale}) instead of integer
 * truncation so odd framebuffer resolutions (e.g. {@code 1921×1081 @ guiScale=3}) map 1:1
 * onto framebuffer pixels with zero missed edge pixels and zero UV stretching.</p>
 */
public final class HudTileBlitRenderState implements GuiElementRenderState {
    private static final Matrix3x2fc IDENTITY_POSE = new Matrix3x2f();
    private static final int WHITE_OPAQUE = 0xFFFFFFFF;

    private final TextureSetup textureSetup;
    private final float x0;
    private final float y0;
    private final float x1;
    private final float y1;
    private final float u0;
    private final float u1;
    private final float v0;
    private final float v1;
    private final ScreenRectangle bounds;

    public HudTileBlitRenderState(
            TextureSetup textureSetup,
            DirtyTileGrid.PixelRect rect,
            int fbWidth,
            int fbHeight,
            int guiScale
    ) {
        this.textureSetup = textureSetup;
        this.x0 = rect.guiX0(guiScale);
        this.y0 = rect.guiY0(guiScale);
        this.x1 = rect.guiX1(guiScale);
        this.y1 = rect.guiY1(guiScale);
        this.u0 = rect.u0(fbWidth);
        this.u1 = rect.u1(fbWidth);
        this.v0 = rect.v0(fbHeight);
        this.v1 = rect.v1(fbHeight);

        int bx0 = (int) Math.floor(this.x0);
        int by0 = (int) Math.floor(this.y0);
        int bx1 = (int) Math.ceil(this.x1);
        int by1 = (int) Math.ceil(this.y1);
        this.bounds = new ScreenRectangle(bx0, by0, Math.max(0, bx1 - bx0), Math.max(0, by1 - by0));
    }

    @Override
    public void buildVertices(VertexConsumer consumer) {
        emitQuad(consumer, x0, y0, x1, y1, u0, u1, v0, v1);
    }

    public static void emitQuad(
            VertexConsumer consumer,
            float x0,
            float y0,
            float x1,
            float y1,
            float u0,
            float u1,
            float v0,
            float v1
    ) {
        consumer.addVertexWith2DPose(IDENTITY_POSE, x0, y0).setUv(u0, v0).setColor(WHITE_OPAQUE);
        consumer.addVertexWith2DPose(IDENTITY_POSE, x0, y1).setUv(u0, v1).setColor(WHITE_OPAQUE);
        consumer.addVertexWith2DPose(IDENTITY_POSE, x1, y1).setUv(u1, v1).setColor(WHITE_OPAQUE);
        consumer.addVertexWith2DPose(IDENTITY_POSE, x1, y0).setUv(u1, v0).setColor(WHITE_OPAQUE);
    }

    @Override
    public RenderPipeline pipeline() {
        return RenderPipelines.GUI_TEXTURED_PREMULTIPLIED_ALPHA;
    }

    @Override
    public TextureSetup textureSetup() {
        return textureSetup;
    }

    @Override
    public ScreenRectangle scissorArea() {
        return null;
    }

    @Override
    public ScreenRectangle bounds() {
        return bounds;
    }
}
