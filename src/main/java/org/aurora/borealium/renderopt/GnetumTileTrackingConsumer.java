package org.aurora.borealium.renderopt;

import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import org.joml.Matrix3x2fc;
import org.joml.Matrix4fc;

/**
 * Reusable zero-allocation {@link VertexConsumer} wrapper that tracks exact per-primitive
 * (per-quad / per-triangle) screen-space bounding boxes into a {@link GnetumTileGrid} while
 * respecting {@link ScreenRectangle} scissor clips and validating 2D GUI coordinate invariants.
 *
 * <p>Unlike Gnetum's single-AABB {@code TileTrackingVertexConsumer}, flushing per quad / triangle
 * ensures multi-quad elements (e.g., disjoint text glyphs, split HUD bars, or grouped icon batches)
 * never inflate their occupied region to the empty convex hull between distant primitives.</p>
 */
public final class GnetumTileTrackingConsumer implements VertexConsumer {
    /**
     * Conservative GUI orthographic Z range. Vanilla {@code GuiRenderer} uses ortho {@code 1000..11000}
     * with a {@code -11000} Z translation, placing standard 2D GUI vertices near {@code 0..10000}.
     */
    private static final float MIN_VALID_GUI_Z = -2000.0f;
    private static final float MAX_VALID_GUI_Z = 12000.0f;

    private VertexConsumer delegate;
    private GnetumTileGrid grid;
    private ScreenRectangle scissor;
    private float scaleX;
    private float scaleY;
    private int primitiveVertexGroup;
    private boolean isLineTopology;

    private int groupVertCount;
    private float minX;
    private float minY;
    private float maxX;
    private float maxY;
    private float maxLineWidth;
    private boolean hasAnyVertex;
    private boolean invalid;

    /**
     * Begins tracking one {@code GuiElementRenderState.buildVertices} call into {@code grid}.
     */
    public VertexConsumer begin(
            VertexConsumer delegate,
            GnetumTileGrid grid,
            PrimitiveTopology topology,
            ScreenRectangle scissor,
            float scaleX,
            float scaleY) {
        this.delegate = delegate;
        this.grid = grid;
        this.scissor = scissor;
        this.scaleX = scaleX;
        this.scaleY = scaleY;
        this.groupVertCount = 0;
        this.minX = Float.POSITIVE_INFINITY;
        this.minY = Float.POSITIVE_INFINITY;
        this.maxX = Float.NEGATIVE_INFINITY;
        this.maxY = Float.NEGATIVE_INFINITY;
        this.maxLineWidth = 1.0f;
        this.hasAnyVertex = false;
        this.invalid = (delegate == null || grid == null || topology == null
                || !Float.isFinite(scaleX) || !Float.isFinite(scaleY)
                || scaleX <= 0.0f || scaleY <= 0.0f);

        if (topology == PrimitiveTopology.QUADS) {
            this.primitiveVertexGroup = 4;
            this.isLineTopology = false;
        } else if (topology == PrimitiveTopology.TRIANGLES) {
            this.primitiveVertexGroup = 3;
            this.isLineTopology = false;
        } else {
            // Strips, fans, lines, and points: flush as one element-wide AABB in end().
            this.primitiveVertexGroup = 0;
            this.isLineTopology = (topology == PrimitiveTopology.LINES
                    || topology == PrimitiveTopology.DEBUG_LINES
                    || topology == PrimitiveTopology.DEBUG_LINE_STRIP);
        }
        return this;
    }

    /**
     * Finishes tracking the current element, flushing any pending primitive vertices.
     *
     * @return {@code true} if all vertices were valid 2D GUI coordinates; {@code false} if an
     *         unknown/non-finite/non-2D transform was detected (caller must fall back to full-screen).
     */
    public boolean end() {
        if (!invalid && groupVertCount > 0) {
            flushPendingBounds();
        }
        boolean ok = !invalid;
        this.delegate = null;
        this.grid = null;
        this.scissor = null;
        return ok;
    }

    public boolean hasAnyVertex() {
        return hasAnyVertex;
    }

    @Override
    public VertexConsumer addVertex(float x, float y, float z) {
        recordVertex(x, y, z);
        delegate.addVertex(x, y, z);
        return this;
    }

    @Override
    public VertexConsumer addVertexWith2DPose(Matrix3x2fc pose, float x, float y) {
        if (pose == null) {
            invalid = true;
            delegate.addVertex(x, y, 0.0f);
            return this;
        }
        float tx = pose.m00() * x + pose.m10() * y + pose.m20();
        float ty = pose.m01() * x + pose.m11() * y + pose.m21();
        recordVertex(tx, ty, 0.0f);
        delegate.addVertex(tx, ty, 0.0f);
        return this;
    }

    @Override
    public VertexConsumer addVertex(Matrix4fc pose, float x, float y, float z) {
        if (pose == null) {
            invalid = true;
            delegate.addVertex(x, y, z);
            return this;
        }
        // Reject projective / perspective matrices (non-affine W row) so unknown 3D transforms
        // conservatively trigger full-screen fallback.
        if (pose.m03() != 0.0f || pose.m13() != 0.0f || pose.m23() != 0.0f || pose.m33() != 1.0f) {
            invalid = true;
        }
        float tx = pose.m00() * x + pose.m10() * y + pose.m20() * z + pose.m30();
        float ty = pose.m01() * x + pose.m11() * y + pose.m21() * z + pose.m31();
        float tz = pose.m02() * x + pose.m12() * y + pose.m22() * z + pose.m32();
        recordVertex(tx, ty, tz);
        delegate.addVertex(tx, ty, tz);
        return this;
    }

    @Override
    public VertexConsumer setColor(int r, int g, int b, int a) {
        delegate.setColor(r, g, b, a);
        return this;
    }

    @Override
    public VertexConsumer setColor(int color) {
        delegate.setColor(color);
        return this;
    }

    @Override
    public VertexConsumer setUv(float u, float v) {
        delegate.setUv(u, v);
        return this;
    }

    @Override
    public VertexConsumer setUv1(int u, int v) {
        delegate.setUv1(u, v);
        return this;
    }

    @Override
    public VertexConsumer setUv2(int u, int v) {
        delegate.setUv2(u, v);
        return this;
    }

    @Override
    public VertexConsumer setUv3(float u, float v) {
        delegate.setUv3(u, v);
        return this;
    }

    @Override
    public VertexConsumer setNormal(float x, float y, float z) {
        delegate.setNormal(x, y, z);
        return this;
    }

    @Override
    public VertexConsumer setLineWidth(float width) {
        if (!Float.isFinite(width) || width < 0.0f) {
            invalid = true;
        } else if (width > maxLineWidth) {
            maxLineWidth = width;
        }
        delegate.setLineWidth(width);
        return this;
    }

    private void recordVertex(float x, float y, float z) {
        hasAnyVertex = true;
        if (invalid) {
            return;
        }
        if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)
                || z < MIN_VALID_GUI_Z || z > MAX_VALID_GUI_Z) {
            invalid = true;
            return;
        }
        if (x < minX) {
            minX = x;
        }
        if (x > maxX) {
            maxX = x;
        }
        if (y < minY) {
            minY = y;
        }
        if (y > maxY) {
            maxY = y;
        }
        groupVertCount++;
        if (primitiveVertexGroup > 0 && groupVertCount >= primitiveVertexGroup) {
            flushPendingBounds();
        }
    }

    private void flushPendingBounds() {
        int extraPad = GnetumTileGrid.DEFAULT_PAD_PX;
        if (isLineTopology) {
            extraPad += (int) Math.ceil(maxLineWidth * 0.5f) + 1;
        }
        if (!grid.markGuiRect(minX, minY, maxX, maxY, scaleX, scaleY, scissor, extraPad)) {
            invalid = true;
        }
        groupVertCount = 0;
        minX = Float.POSITIVE_INFINITY;
        minY = Float.POSITIVE_INFINITY;
        maxX = Float.NEGATIVE_INFINITY;
        maxY = Float.NEGATIVE_INFINITY;
    }
}
