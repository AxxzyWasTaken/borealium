package org.aurora.borealium.renderopt;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PolygonMode;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import net.minecraft.resources.Identifier;
import org.aurora.borealium.compat.BorealiumMixinPlugin;
import org.joml.Matrix3x2f;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Comprehensive unit tests for Wave 9B-2 (Gnetum sparse / occupied-tile HUD composite).
 */
final class GnetumSparseCompositeTest {

    private static final int M4_WIDTH = 3428;
    private static final int M4_HEIGHT = 2124;
    private static final int M4_GUI_SCALE = 4; // 857 x 531 GUI units (exact integer ratio)

    private static final Vector4f TRANSPARENT_BLACK = new Vector4f(0.0f, 0.0f, 0.0f, 0.0f);
    private static final Vector4f OPAQUE_BLACK = new Vector4f(0.0f, 0.0f, 0.0f, 1.0f);

    private RenderPipeline gnetumFastBlit;
    private RenderPipeline gnetumBlit;
    private RenderPipeline gnetumQuadFastBlit;
    private RenderPipeline gnetumQuadBlit;
    private RenderPipeline standardGuiQuadPipeline;
    private RenderPipeline standardGuiTriPipeline;
    private RenderPipeline standardGuiLinePipeline;
    private RenderPipeline proceduralFullscreenPipeline;

    @BeforeEach
    void setUp() {
        GnetumSparseCompositeController.resetForTesting();
        GnetumSparseConfig.setMasterActiveOverrideForTesting(true);

        gnetumFastBlit = stubPipeline("gnetum", "fast_blit_pipeline", PrimitiveTopology.TRIANGLES);
        gnetumBlit = stubPipeline("gnetum", "blit_pipeline", PrimitiveTopology.TRIANGLES);
        gnetumQuadFastBlit = stubPipeline("gnetum", "quad_fast_blit_pipeline", PrimitiveTopology.QUADS);
        gnetumQuadBlit = stubPipeline("gnetum", "quad_blit_pipeline", PrimitiveTopology.QUADS);
        standardGuiQuadPipeline = stubPipeline("minecraft", "pipeline/gui_textured", PrimitiveTopology.QUADS);
        standardGuiTriPipeline = stubPipeline("minecraft", "pipeline/gui_tri", PrimitiveTopology.TRIANGLES);
        standardGuiLinePipeline = stubPipeline("minecraft", "pipeline/gui_lines", PrimitiveTopology.LINES);
        proceduralFullscreenPipeline = stubPipeline("somemod", "custom_fullscreen_pass", PrimitiveTopology.TRIANGLES);
    }

    @AfterEach
    void tearDown() {
        GnetumSparseCompositeController.resetForTesting();
    }

    @Test
    void killSwitchParsingAndRuntimeGating() {
        assertTrue(GnetumSparseConfig.parseEnabled(null));
        assertTrue(GnetumSparseConfig.parseEnabled(""));
        assertTrue(GnetumSparseConfig.parseEnabled("   "));
        assertTrue(GnetumSparseConfig.parseEnabled("true"));
        assertTrue(GnetumSparseConfig.parseEnabled("TRUE"));
        assertTrue(GnetumSparseConfig.parseEnabled("1"));
        assertFalse(GnetumSparseConfig.parseEnabled("false"));
        assertFalse(GnetumSparseConfig.parseEnabled("FALSE"));
        assertFalse(GnetumSparseConfig.parseEnabled(" False "));

        GnetumSparseCompositeController.setQuadPipelinesForTesting(gnetumQuadFastBlit, gnetumQuadBlit);
        StubGpuTexture front = new StubGpuTexture("gnetum_front / Color", M4_WIDTH, M4_HEIGHT);
        recordSimpleQuadInto(front, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE, 300, 500, 482, 522, null);

        // Explicit kill-switch OFF -> keep original full-screen state, status reports off.
        GnetumSparseConfig.setEnabledOverrideForTesting(false);
        assertFalse(GnetumSparseConfig.isActive());
        assertEquals("gnetumSparse=off", GnetumSparseCompositeController.statusText());
        GuiElementRenderState blit = stubBlitElement(gnetumFastBlit, front, null);
        var disabledRes = GnetumSparseCompositeController.evaluateComposite(
                blit, false, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        assertFalse(disabledRes.replaced());
        assertSame(blit, disabledRes.state());
        assertEquals(GnetumSparseCompositeController.FallbackReason.DISABLED, disabledRes.fallbackReason());

        // Kill-switch ON, master toggle OFF -> disabled AND invalidates any render recorded while off.
        GnetumSparseConfig.setEnabledOverrideForTesting(true);
        GnetumSparseConfig.setMasterActiveOverrideForTesting(false);
        assertFalse(GnetumSparseConfig.isActive());
        GnetumSparseCompositeController.beginGuiRender(front, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        GnetumSparseCompositeController.endGuiRender();

        // Re-enabling master toggle MUST still fall back until the next clean transparent clear.
        GnetumSparseConfig.setMasterActiveOverrideForTesting(true);
        var staleRes = GnetumSparseCompositeController.evaluateComposite(
                blit, false, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        assertFalse(staleRes.replaced());
        assertEquals(GnetumSparseCompositeController.FallbackReason.FALLBACK_FLAGGED, staleRes.fallbackReason());

        // Fresh transparent clear + draw restores sparse replacement immediately.
        recordSimpleQuadInto(front, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE, 300, 500, 482, 522, null);
        var activeRes = GnetumSparseCompositeController.evaluateComposite(
                blit, false, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        assertTrue(activeRes.replaced());
        assertInstanceOf(GnetumSparseCompositeState.class, activeRes.state());
        assertTrue(GnetumSparseCompositeController.statusText().startsWith("gnetumSparse=ON (repl=1"));
    }

    @Test
    void multiPassUnionAndDoubleBufferSwapByTextureIdentity() {
        GnetumSparseCompositeController.setQuadPipelinesForTesting(gnetumQuadFastBlit, gnetumQuadBlit);
        StubGpuTexture texA = new StubGpuTexture("gnetum_back / Color", M4_WIDTH, M4_HEIGHT);
        StubGpuTexture texB = new StubGpuTexture("gnetum_front / Color", M4_WIDTH, M4_HEIGHT);

        // Cycle 1 on texA (back): clear once, accumulate Pass 1 (hotbar) + Pass 2 (top-left FPS).
        GnetumSparseCompositeController.onClearColor(texA, TRANSPARENT_BLACK);

        GnetumSparseCompositeController.beginGuiRender(texA, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        emitQuadElement(standardGuiQuadPipeline, 337.5f, 509.0f, 519.5f, 531.0f, null);
        GnetumSparseCompositeController.endGuiRender();
        int pass1Tiles = GnetumSparseCompositeController.getTrackedGridForTesting(texA).occupiedTileCount();
        assertTrue(pass1Tiles > 0);

        // Pass 2 on next frame without clearing texA -> tiles UNION!
        GnetumSparseCompositeController.beginGuiRender(texA, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        emitQuadElement(standardGuiQuadPipeline, 4.0f, 4.0f, 90.0f, 22.0f, null);
        GnetumSparseCompositeController.endGuiRender();
        int pass1And2Tiles = GnetumSparseCompositeController.getTrackedGridForTesting(texA).occupiedTileCount();
        assertTrue(pass1And2Tiles > pass1Tiles, "Pass 2 must union with Pass 1 tiles");

        // Swap: texA is now front, texB is now back and cleared for Cycle 2.
        GnetumSparseCompositeController.onClearColor(texB, TRANSPARENT_BLACK);

        // Compositing texA uses the complete Pass 1 U Pass 2 coverage!
        var compA = GnetumSparseCompositeController.evaluateComposite(
                stubBlitElement(gnetumFastBlit, texA, null),
                false, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        assertTrue(compA.replaced());
        assertEquals(pass1And2Tiles, compA.occupiedTiles());
        GnetumSparseCompositeState stateA = assertInstanceOf(GnetumSparseCompositeState.class, compA.state());
        assertSame(gnetumQuadFastBlit, stateA.pipeline());
        assertEquals(2, stateA.rects().length, "Two disjoint regions (top-left + bottom hotbar) -> 2 merged quads");

        // texB was cleared with no draws yet -> dropCurrentFrame scenario keeps texA valid while texB is empty.
        var compBEmpty = GnetumSparseCompositeController.evaluateComposite(
                stubBlitElement(gnetumFastBlit, texB, null),
                false, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        assertFalse(compBEmpty.replaced());
        assertEquals(GnetumSparseCompositeController.FallbackReason.EMPTY_GRID, compBEmpty.fallbackReason());

        // texA is STILL untouched and cached!
        var compAAgain = GnetumSparseCompositeController.evaluateComposite(
                stubBlitElement(gnetumFastBlit, texA, null),
                false, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        assertTrue(compAAgain.replaced());
        assertSame(
                stateA.rects(),
                ((GnetumSparseCompositeState) compAAgain.state()).rects(),
                "Merged rect array must stay cached across steady-state frames with zero rebuild");
    }

    @Test
    void explicitGridUnionCombinesPassesExactly() {
        GnetumTileGrid g1 = new GnetumTileGrid();
        GnetumTileGrid g2 = new GnetumTileGrid();
        g1.reset(M4_WIDTH, M4_HEIGHT);
        g2.reset(M4_WIDTH, M4_HEIGHT);

        g1.markPixelRect(0, 0, 64, 64, 2);
        g2.markPixelRect(3300, 2000, 3428, 2124, 2);
        assertTrue(g1.unionFrom(g2));

        assertTrue(g1.isTileOccupied(0, 0));
        assertTrue(g1.isTileOccupied(g1.cols() - 1, g1.rows() - 1));
        assertFalse(g1.isTileOccupied(g1.cols() / 2, g1.rows() / 2));

        // Mismatched dimensions fail cleanly.
        GnetumTileGrid otherSize = new GnetumTileGrid();
        otherSize.reset(1920, 1080);
        assertFalse(g1.unionFrom(otherSize));
    }

    @Test
    void perQuadTrackingAndScissorClippingEliminateConvexHullOverdraw() {
        GnetumSparseCompositeController.setQuadPipelinesForTesting(gnetumQuadFastBlit, gnetumQuadBlit);
        StubGpuTexture tex = new StubGpuTexture("gnetum_back / Color", M4_WIDTH, M4_HEIGHT);
        GnetumSparseCompositeController.onClearColor(tex, TRANSPARENT_BLACK);

        // One single GuiElementRenderState emitting TWO far-apart quads (top-left + bottom-right).
        GnetumSparseCompositeController.beginGuiRender(tex, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        GuiElementRenderState multiQuad = new StubElement(standardGuiQuadPipeline, null, vc -> {
            emitRawQuad(vc, 5.0f, 5.0f, 25.0f, 20.0f);
            emitRawQuad(vc, 820.0f, 500.0f, 850.0f, 525.0f);
        });
        RecordingVertexConsumer sink = new RecordingVertexConsumer();
        VertexConsumer wrapped = GnetumSparseCompositeController.beginTrackingElement(sink, multiQuad);
        multiQuad.buildVertices(wrapped);
        GnetumSparseCompositeController.endTrackingElement();
        GnetumSparseCompositeController.endGuiRender();

        GnetumTileGrid grid = GnetumSparseCompositeController.getTrackedGridForTesting(tex);
        assertFalse(grid.isTileOccupied(grid.cols() / 2, grid.rows() / 2),
                "Disjoint quads in one element must NOT mark the empty center between them");
        assertTrue(grid.mergedPixelCoverageRatio() < 0.01f,
                "Expected <1% coverage for two small corner quads, got " + grid.mergedPixelCoverageRatio());

        // Scissor clipping: full-width banner clipped to a tiny 40x20 GUI scissor box.
        GnetumSparseCompositeController.onClearColor(tex, TRANSPARENT_BLACK);
        GnetumSparseCompositeController.beginGuiRender(tex, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        ScreenRectangle scissor = new ScreenRectangle(100, 100, 40, 20);
        emitQuadElement(standardGuiQuadPipeline, 0.0f, 0.0f, 857.0f, 531.0f, scissor);
        // Also verify empty scissor clips completely.
        emitQuadElement(standardGuiQuadPipeline, 500.0f, 300.0f, 700.0f, 400.0f, ScreenRectangle.empty());
        GnetumSparseCompositeController.endGuiRender();

        assertFalse(grid.isTileOccupied(0, 0), "Scissor must exclude top-left outside scissor");
        assertFalse(grid.isTileOccupied(grid.cols() - 1, grid.rows() - 1), "Scissor must exclude bottom-right");
        assertFalse(grid.isTileOccupied(550 * M4_GUI_SCALE / 32, 350 * M4_GUI_SCALE / 32),
                "Empty scissor must mark zero tiles");
        assertTrue(grid.isTileOccupied(110 * M4_GUI_SCALE / 32, 110 * M4_GUI_SCALE / 32),
                "Inside scissor must be marked");
    }

    @Test
    void disjointMergingAndUvBitExactnessAtRetinaAndOddResolutions() {
        verifyDisjointAndUvExactness(M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE, M4_WIDTH, M4_HEIGHT);
        // Odd non-multiple-of-32 resolution and odd GUI scale 3 (1921x1081 @ guiScale=3).
        verifyDisjointAndUvExactness(1921, 1081, 3, 1921, 1081);
        // Downscale ON with exact integer ratio (857x531 FBO for 3428x2124 @ guiScale=4).
        verifyDisjointAndUvExactness(857, 531, M4_GUI_SCALE, M4_WIDTH, M4_HEIGHT);
    }

    private void verifyDisjointAndUvExactness(int fbW, int fbH, int guiScale, int winW, int winH) {
        GnetumSparseCompositeController.resetForTesting();
        GnetumSparseCompositeController.setQuadPipelinesForTesting(gnetumQuadFastBlit, gnetumQuadBlit);

        StubGpuTexture tex = new StubGpuTexture("gnetum_front / Color", fbW, fbH);
        GnetumSparseCompositeController.onClearColor(tex, TRANSPARENT_BLACK);
        GnetumSparseCompositeController.beginGuiRender(tex, winW, winH, guiScale);

        // L-shape + right edge + bottom edge + triangle + line to exercise edge clamping and merging.
        float orthoW = (float) winW / (float) guiScale;
        float orthoH = (float) winH / (float) guiScale;
        emitQuadElement(standardGuiQuadPipeline, 10.25f, 12.75f, 80.5f, 30.0f, null);
        emitQuadElement(standardGuiQuadPipeline, 10.25f, 30.0f, 35.0f, 95.5f, null);
        emitQuadElement(standardGuiQuadPipeline, orthoW - 25.0f, orthoH - 18.0f, orthoW, orthoH, null);

        // Triangle element using Matrix3x2f 2D pose.
        GuiElementRenderState tri = new StubElement(standardGuiTriPipeline, null, vc -> {
            Matrix3x2f pose = new Matrix3x2f().translate(200.0f, 100.0f);
            vc.addVertexWith2DPose(pose, 0.0f, 0.0f);
            vc.addVertexWith2DPose(pose, 20.0f, 0.0f);
            vc.addVertexWith2DPose(pose, 10.0f, 15.0f);
        });
        RecordingVertexConsumer triSink = new RecordingVertexConsumer();
        VertexConsumer triWrapped = GnetumSparseCompositeController.beginTrackingElement(triSink, tri);
        tri.buildVertices(triWrapped);
        GnetumSparseCompositeController.endTrackingElement();

        // Line element with setLineWidth.
        GuiElementRenderState line = new StubElement(standardGuiLinePipeline, null, vc -> {
            vc.addVertex(300.0f, 200.0f, 0.0f).setLineWidth(6.0f);
            vc.addVertex(340.0f, 200.0f, 0.0f).setLineWidth(6.0f);
        });
        RecordingVertexConsumer lineSink = new RecordingVertexConsumer();
        VertexConsumer lineWrapped = GnetumSparseCompositeController.beginTrackingElement(lineSink, line);
        line.buildVertices(lineWrapped);
        GnetumSparseCompositeController.endTrackingElement();

        GnetumSparseCompositeController.endGuiRender();

        var res = GnetumSparseCompositeController.evaluateComposite(
                stubBlitElement(gnetumFastBlit, tex, null), false, winW, winH, guiScale);
        assertTrue(res.replaced(), "Expected sparse composite for " + fbW + "x" + fbH);
        GnetumSparseCompositeState sparse = assertInstanceOf(GnetumSparseCompositeState.class, res.state());
        GnetumTileGrid grid = GnetumSparseCompositeController.getTrackedGridForTesting(tex);
        GnetumTileGrid.PixelRect[] rects = sparse.rects();

        // 1. Disjointness: zero overlap between any pair of emitted rects.
        for (int i = 0; i < rects.length; i++) {
            GnetumTileGrid.PixelRect a = rects[i];
            assertTrue(a.x0() >= 0 && a.x0() < a.x1() && a.x1() <= fbW);
            assertTrue(a.y0() >= 0 && a.y0() < a.y1() && a.y1() <= fbH);
            for (int j = i + 1; j < rects.length; j++) {
                GnetumTileGrid.PixelRect b = rects[j];
                boolean overlaps = a.x0() < b.x1() && a.x1() > b.x0()
                        && a.y0() < b.y1() && a.y1() > b.y0();
                assertFalse(overlaps, "Merged rects must be strictly disjoint: " + a + " vs " + b);
            }
        }

        // 2. Exact coverage: every occupied tile is 100% covered and unoccupied tiles are NOT covered.
        long expectedOccupiedPixels = 0L;
        for (int r = 0; r < grid.rows(); r++) {
            for (int c = 0; c < grid.cols(); c++) {
                int tx0 = c * GnetumTileGrid.TILE_SIZE_PX;
                int ty0 = r * GnetumTileGrid.TILE_SIZE_PX;
                int tx1 = Math.min(tx0 + GnetumTileGrid.TILE_SIZE_PX, fbW);
                int ty1 = Math.min(ty0 + GnetumTileGrid.TILE_SIZE_PX, fbH);
                int midX = (tx0 + tx1) / 2;
                int midY = (ty0 + ty1) / 2;
                int covering = 0;
                for (GnetumTileGrid.PixelRect rect : rects) {
                    if (midX >= rect.x0() && midX < rect.x1() && midY >= rect.y0() && midY < rect.y1()) {
                        covering++;
                    }
                }
                if (grid.isTileOccupied(c, r)) {
                    assertEquals(1, covering, "Occupied tile (" + c + "," + r + ") must be covered exactly once");
                    expectedOccupiedPixels += (long) (tx1 - tx0) * (long) (ty1 - ty0);
                } else {
                    assertEquals(0, covering, "Empty tile (" + c + "," + r + ") must not be covered");
                }
            }
        }
        assertEquals(expectedOccupiedPixels, grid.mergedPixelArea());

        // 3. Emit vertices and verify exact winding + Y-flipped UVs at every quad's corners & interior pixel centers.
        RecordingVertexConsumer out = new RecordingVertexConsumer();
        sparse.buildVertices(out);
        assertEquals(rects.length * 4, out.vertices.size());

        for (int i = 0; i < rects.length; i++) {
            GnetumTileGrid.PixelRect r = rects[i];
            Vertex v00 = out.vertices.get(i * 4);     // top-left
            Vertex v01 = out.vertices.get(i * 4 + 1); // bottom-left
            Vertex v11 = out.vertices.get(i * 4 + 2); // bottom-right
            Vertex v10 = out.vertices.get(i * 4 + 3); // top-right

            // Exact CCW order matching FramebufferBlitter$TiledRenderState.quad:
            assertEquals(v00.x, v01.x, 1e-6f);
            assertEquals(v10.x, v11.x, 1e-6f);
            assertEquals(v00.y, v10.y, 1e-6f);
            assertEquals(v01.y, v11.y, 1e-6f);
            assertEquals(0.0f, v00.z);

            // Sample pixel centers near corners and midpoint of rect: interpolated UV must match fullscreen!
            int[] sampleXs = {r.x0(), (r.x0() + r.x1() - 1) / 2, r.x1() - 1};
            int[] sampleYs = {r.y0(), (r.y0() + r.y1() - 1) / 2, r.y1() - 1};
            for (int px : sampleXs) {
                for (int py : sampleYs) {
                    double screenGuiX = ((px + 0.5) / fbW) * orthoW;
                    double screenGuiY = ((py + 0.5) / fbH) * orthoH;
                    double tx = (screenGuiX - v00.x) / (v10.x - v00.x);
                    double ty = (screenGuiY - v00.y) / (v01.y - v00.y);
                    double interpU = v00.u + tx * (v10.u - v00.u);
                    double interpV = v00.v + ty * (v01.v - v00.v);

                    double fullscreenU = (px + 0.5) / fbW;
                    double fullscreenV = 1.0 - (py + 0.5) / fbH;
                    assertEquals(fullscreenU, interpU, 1e-5, "U mismatch at pixel " + px + "," + py);
                    assertEquals(fullscreenV, interpV, 1e-5, "V mismatch at pixel " + px + "," + py);
                }
            }
        }
    }

    @Test
    void realisticM4MaxHudWorkloadAchievesOver90PercentFragmentReduction() {
        GnetumSparseCompositeController.setQuadPipelinesForTesting(gnetumQuadFastBlit, gnetumQuadBlit);
        StubGpuTexture tex = new StubGpuTexture("gnetum_front / Color", M4_WIDTH, M4_HEIGHT);
        GnetumSparseCompositeController.onClearColor(tex, TRANSPARENT_BLACK);
        GnetumSparseCompositeController.beginGuiRender(tex, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);

        // Typical gameplay HUD at 3428x2124 @ guiScale=4 (857 x 531 GUI units):
        // 1. Crosshair (15x15 centered)
        emitQuadElement(standardGuiQuadPipeline, 421.0f, 258.0f, 436.0f, 273.0f, null);
        // 2. Hotbar (182x22 at bottom center)
        emitQuadElement(standardGuiQuadPipeline, 337.5f, 509.0f, 519.5f, 531.0f, null);
        // 3. Health + armor + food + XP bar (182x24 right above hotbar)
        emitQuadElement(standardGuiQuadPipeline, 337.5f, 483.0f, 519.5f, 507.0f, null);
        // 4. 3 lines of chat (bottom-left)
        emitQuadElement(standardGuiQuadPipeline, 2.0f, 446.0f, 240.0f, 476.0f, null);
        // 5. Compact top-left FPS/coords HUD badge
        emitQuadElement(standardGuiQuadPipeline, 4.0f, 4.0f, 110.0f, 22.0f, null);

        GnetumSparseCompositeController.endGuiRender();

        var res = GnetumSparseCompositeController.evaluateComposite(
                stubBlitElement(gnetumFastBlit, tex, null), false, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        assertTrue(res.replaced());
        float reductionPct = (1.0f - res.coverageRatio()) * 100.0f;
        GnetumTileGrid grid = GnetumSparseCompositeController.getTrackedGridForTesting(tex);
        System.out.printf(
                java.util.Locale.ROOT,
                "[Wave9B-2 M4Max 3428x2124] occupiedTiles=%d/%d mergedQuads=%d pixels=%d/%d coverage=%.2f%% reduction=%.2f%%%n",
                res.occupiedTiles(), res.totalTiles(), res.mergedQuads(),
                grid.mergedPixelArea(), (long) M4_WIDTH * M4_HEIGHT,
                res.coverageRatio() * 100.0f, reductionPct);
        assertTrue(res.coverageRatio() < 0.08f,
                "Expected <8% coverage on typical M4 Max HUD, got " + (res.coverageRatio() * 100.0f) + "%");
        assertTrue(res.mergedQuads() <= 10,
                "Expected <=10 merged quads on typical HUD, got " + res.mergedQuads());
        assertTrue(reductionPct > 92.0f,
                "Expected >92% fragment reduction vs 3428x2124 fullscreen, got " + reductionPct + "%");
    }

    @Test
    void guiExecuteDrawRangePassPreservesTrackingWhileExternalPassFallsBack() {
        GnetumSparseCompositeController.setQuadPipelinesForTesting(gnetumQuadFastBlit, gnetumQuadBlit);
        StubGpuTexture tex = new StubGpuTexture("gnetum_back / Color", M4_WIDTH, M4_HEIGHT);
        GnetumSparseCompositeController.onClearColor(tex, TRANSPARENT_BLACK);

        // Simulate GuiRenderer.render(): prepare() records HUD quad, then executeDrawRange() opens
        // a RenderPass targeting gnetum_back. This MUST NOT falsely trigger full-screen fallback.
        GnetumSparseCompositeController.beginGuiRender(tex, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        emitQuadElement(standardGuiQuadPipeline, 337.5f, 509.0f, 519.5f, 531.0f, null);
        GnetumSparseCompositeController.beginGuiExecuteDrawRangeTexture(tex);
        RenderPassDescriptor guiPass = RenderPassDescriptor.builder(() -> "GUI")
                .withColorAttachment(new StubGpuTextureView(tex), Optional.empty())
                .build();
        GnetumSparseCompositeController.onCreateRenderPass(guiPass);
        GnetumSparseCompositeController.endGuiExecuteDrawRange();
        GnetumSparseCompositeController.endGuiRender();

        var ok = GnetumSparseCompositeController.evaluateComposite(
                stubBlitElement(gnetumFastBlit, tex, null), false, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        assertTrue(ok.replaced(), "GuiRenderer.executeDrawRange pass must keep sparse tracking active");

        // Now simulate a RenderPass with transparent-black load-clear inside executeDrawRange -> resets grid cleanly.
        GnetumSparseCompositeController.beginGuiExecuteDrawRangeTexture(tex);
        RenderPassDescriptor clearPass = RenderPassDescriptor.builder(() -> "GUI clear")
                .withColorAttachment(new StubGpuTextureView(tex), Optional.of(TRANSPARENT_BLACK))
                .build();
        GnetumSparseCompositeController.onCreateRenderPass(clearPass);
        GnetumSparseCompositeController.endGuiExecuteDrawRange();
        assertTrue(GnetumSparseCompositeController.getTrackedGridForTesting(tex).isEmpty());
        assertFalse(GnetumSparseCompositeController.isTextureFallbackForTesting(tex));

        // Now simulate an opaque load-clear render pass -> must fall back.
        GnetumSparseCompositeController.beginGuiExecuteDrawRangeTexture(tex);
        RenderPassDescriptor opaqueClearPass = RenderPassDescriptor.builder(() -> "Opaque clear")
                .withColorAttachment(new StubGpuTextureView(tex), Optional.of(OPAQUE_BLACK))
                .build();
        GnetumSparseCompositeController.onCreateRenderPass(opaqueClearPass);
        GnetumSparseCompositeController.endGuiExecuteDrawRange();
        assertTrue(GnetumSparseCompositeController.isTextureFallbackForTesting(tex));
    }

    @Test
    void allSafetyFallbacksPreserveOriginalFullScreenComposite() {
        GnetumSparseCompositeController.setQuadPipelinesForTesting(gnetumQuadFastBlit, gnetumQuadBlit);

        // 1. Untracked texture (never cleared).
        StubGpuTexture untracked = new StubGpuTexture("gnetum_front / Color", M4_WIDTH, M4_HEIGHT);
        GuiElementRenderState blitUntracked = stubBlitElement(gnetumFastBlit, untracked, null);
        var rUntracked = GnetumSparseCompositeController.evaluateComposite(
                blitUntracked, false, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        assertFalse(rUntracked.replaced());
        assertEquals(GnetumSparseCompositeController.FallbackReason.UNTRACKED, rUntracked.fallbackReason());

        // 2. Active Screen or Overlay open.
        StubGpuTexture tex = new StubGpuTexture("gnetum_front / Color", M4_WIDTH, M4_HEIGHT);
        recordSimpleQuadInto(tex, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE, 337, 509, 519, 531, null);
        var rScreen = GnetumSparseCompositeController.evaluateComposite(
                stubBlitElement(gnetumFastBlit, tex, null), true, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        assertFalse(rScreen.replaced());
        assertEquals(GnetumSparseCompositeController.FallbackReason.SCREEN_OR_OVERLAY_ACTIVE, rScreen.fallbackReason());

        // 3. Non-transparent clear color -> fallback.
        GnetumSparseCompositeController.onClearColor(tex, OPAQUE_BLACK);
        GnetumSparseCompositeController.beginGuiRender(tex, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        emitQuadElement(standardGuiQuadPipeline, 337, 509, 519, 531, null);
        GnetumSparseCompositeController.endGuiRender();
        var rOpaqueClear = GnetumSparseCompositeController.evaluateComposite(
                stubBlitElement(gnetumFastBlit, tex, null), false, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        assertFalse(rOpaqueClear.replaced());
        assertEquals(GnetumSparseCompositeController.FallbackReason.FALLBACK_FLAGGED, rOpaqueClear.fallbackReason());

        // 4. Non-GuiRenderer direct render pass (3D hand / cubeMap / custom mod pass) -> fallback.
        recordSimpleQuadInto(tex, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE, 337, 509, 519, 531, null);
        RenderPassDescriptor directPass = RenderPassDescriptor.builder(() -> "Hand3D")
                .withColorAttachment(new StubGpuTextureView(tex), Optional.empty())
                .build();
        GnetumSparseCompositeController.onCreateRenderPass(directPass);
        var rDirectPass = GnetumSparseCompositeController.evaluateComposite(
                stubBlitElement(gnetumFastBlit, tex, null), false, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        assertFalse(rDirectPass.replaced());
        assertEquals(GnetumSparseCompositeController.FallbackReason.FALLBACK_FLAGGED, rDirectPass.fallbackReason());

        // 5. Direct texture copy / write -> fallback.
        recordSimpleQuadInto(tex, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE, 337, 509, 519, 531, null);
        GnetumSparseCompositeController.onTextureDirectWrite(tex);
        var rDirectWrite = GnetumSparseCompositeController.evaluateComposite(
                stubBlitElement(gnetumFastBlit, tex, null), false, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        assertFalse(rDirectWrite.replaced());
        assertEquals(GnetumSparseCompositeController.FallbackReason.FALLBACK_FLAGGED, rDirectWrite.fallbackReason());

        // 6. Blur pass while targeting Gnetum FBO -> fallback.
        GnetumSparseCompositeController.onClearColor(tex, TRANSPARENT_BLACK);
        GnetumSparseCompositeController.beginGuiRender(tex, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        emitQuadElement(standardGuiQuadPipeline, 337, 509, 519, 531, null);
        GnetumSparseCompositeController.onGuiBlur();
        GnetumSparseCompositeController.endGuiRender();
        var rBlur = GnetumSparseCompositeController.evaluateComposite(
                stubBlitElement(gnetumFastBlit, tex, null), false, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        assertFalse(rBlur.replaced());
        assertEquals(GnetumSparseCompositeController.FallbackReason.FALLBACK_FLAGGED, rBlur.fallbackReason());

        // 7. Unknown / non-2D transforms: NaN, Z out of GUI ortho range, projective Matrix4f, procedural fullscreen shader.
        assertInvalidElementTriggersFallback(tex, new StubElement(standardGuiQuadPipeline, null,
                vc -> emitRawQuad(vc, Float.NaN, 0, 10, 10)));
        assertInvalidElementTriggersFallback(tex, new StubElement(standardGuiQuadPipeline, null, vc -> {
            vc.addVertex(10, 10, 50000.0f);
            vc.addVertex(10, 20, 50000.0f);
            vc.addVertex(20, 20, 50000.0f);
            vc.addVertex(20, 10, 50000.0f);
        }));
        assertInvalidElementTriggersFallback(tex, new StubElement(standardGuiQuadPipeline, null, vc -> {
            Matrix4f proj = new Matrix4f().perspective((float) Math.toRadians(70.0), 1.6f, 0.05f, 1000.0f);
            vc.addVertex(proj, 0, 0, -1);
            vc.addVertex(proj, 1, 0, -1);
            vc.addVertex(proj, 1, 1, -1);
            vc.addVertex(proj, 0, 1, -1);
        }));
        assertInvalidElementTriggersFallback(tex, new StubElement(proceduralFullscreenPipeline, null,
                vc -> emitRawQuad(vc, 0, 0, 10, 10)));

        // 8. Dimension mismatch (odd non-integer downscale ratio).
        StubGpuTexture oddDownscale = new StubGpuTexture("gnetum_front / Color", 640, 360);
        GnetumSparseCompositeController.onClearColor(oddDownscale, TRANSPARENT_BLACK);
        GnetumSparseCompositeController.beginGuiRender(oddDownscale, 1921, 1081, 3);
        GnetumSparseCompositeController.endGuiRender();
        assertTrue(GnetumSparseCompositeController.isTextureFallbackForTesting(oddDownscale));

        // 9. Coverage cutoff BOTH sides (<=55% sparse vs >55% full-screen fallback).
        GnetumSparseCompositeController.onClearColor(tex, TRANSPARENT_BLACK);
        GnetumSparseCompositeController.beginGuiRender(tex, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        // 50% height full width -> ~51% tile coverage -> MUST replace sparsely!
        emitQuadElement(standardGuiQuadPipeline, 0, 0, 857, 260, null);
        GnetumSparseCompositeController.endGuiRender();
        var rBelowCutoff = GnetumSparseCompositeController.evaluateComposite(
                stubBlitElement(gnetumFastBlit, tex, null), false, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        assertTrue(rBelowCutoff.replaced(), "50% coverage must stay on sparse path");

        // Extend to 58% height -> MUST fall back to full-screen!
        GnetumSparseCompositeController.beginGuiRender(tex, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        emitQuadElement(standardGuiQuadPipeline, 0, 260, 857, 315, null);
        GnetumSparseCompositeController.endGuiRender();
        var rAboveCutoff = GnetumSparseCompositeController.evaluateComposite(
                stubBlitElement(gnetumFastBlit, tex, null), false, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        assertFalse(rAboveCutoff.replaced(), ">55% coverage must fall back to full-screen");
        assertEquals(GnetumSparseCompositeController.FallbackReason.EXCEEDS_COVERAGE_CUTOFF, rAboveCutoff.fallbackReason());
    }

    @Test
    void pipelineVariantsPreserveFastVsNormalAndScissorSetup() {
        GnetumSparseCompositeController.setQuadPipelinesForTesting(gnetumQuadFastBlit, gnetumQuadBlit);
        StubGpuTexture tex = new StubGpuTexture("gnetum_front / Color", M4_WIDTH, M4_HEIGHT);
        recordSimpleQuadInto(tex, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE, 337, 509, 519, 531, null);

        ScreenRectangle customScissor = new ScreenRectangle(10, 10, 800, 500);

        // FAST_BLIT -> QUAD_FAST_BLIT
        var rFast = GnetumSparseCompositeController.evaluateComposite(
                stubBlitElement(gnetumFastBlit, tex, customScissor), false, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        assertTrue(rFast.replaced());
        assertSame(gnetumQuadFastBlit, rFast.state().pipeline());
        assertEquals(customScissor, rFast.state().scissorArea());

        // BLIT -> QUAD_BLIT
        var rNormal = GnetumSparseCompositeController.evaluateComposite(
                stubBlitElement(gnetumBlit, tex, null), false, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        assertTrue(rNormal.replaced());
        assertSame(gnetumQuadBlit, rNormal.state().pipeline());

        // QUAD_FAST_BLIT -> keeps QUAD_FAST_BLIT directly (even without reflection!)
        GnetumSparseCompositeController.setQuadPipelinesForTesting(null, null);
        var rQuadFast = GnetumSparseCompositeController.evaluateComposite(
                stubBlitElement(gnetumQuadFastBlit, tex, null), false, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        assertTrue(rQuadFast.replaced());
        assertSame(gnetumQuadFastBlit, rQuadFast.state().pipeline());

        // QUAD_BLIT -> keeps QUAD_BLIT directly
        var rQuadNormal = GnetumSparseCompositeController.evaluateComposite(
                stubBlitElement(gnetumQuadBlit, tex, null), false, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        assertTrue(rQuadNormal.replaced());
        assertSame(gnetumQuadBlit, rQuadNormal.state().pipeline());
    }

    @Test
    void adversarialCheckerboardFragmentationAndResizeOscillation() {
        GnetumSparseCompositeController.setQuadPipelinesForTesting(gnetumQuadFastBlit, gnetumQuadBlit);
        StubGpuTexture tex = new StubGpuTexture("gnetum_front / Color", M4_WIDTH, M4_HEIGHT);

        // Case A: Checkerboard confined to bottom 25% of viewport (>64 disjoint tiles, tight AABB <= 55%).
        GnetumSparseCompositeController.onClearColor(tex, TRANSPARENT_BLACK);
        GnetumTileGrid grid = GnetumSparseCompositeController.getTrackedGridForTesting(tex);
        for (int r = grid.rows() - 14; r < grid.rows(); r++) {
            for (int c = 0; c < grid.cols(); c++) {
                if (((r + c) & 1) == 0) {
                    grid.markPixelRect(c * 32 + 8, r * 32 + 8, c * 32 + 24, r * 32 + 24, 2);
                }
            }
        }
        var resCompact = GnetumSparseCompositeController.evaluateComposite(
                stubBlitElement(gnetumFastBlit, tex, null), false, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        assertTrue(resCompact.replaced(), "Fragmented bottom region should collapse to 1 tight AABB quad");
        assertTrue(grid.wasCollapsedToTightAabb());
        assertEquals(1, resCompact.mergedQuads());

        // Case B: Checkerboard spanning entire screen (>64 disjoint tiles, tight AABB = 100% > 55%).
        GnetumSparseCompositeController.onClearColor(tex, TRANSPARENT_BLACK);
        for (int r = 0; r < grid.rows(); r += 2) {
            for (int c = 0; c < grid.cols(); c += 2) {
                grid.markPixelRect(c * 32 + 8, r * 32 + 8, c * 32 + 24, r * 32 + 24, 2);
            }
        }
        var resFullChecker = GnetumSparseCompositeController.evaluateComposite(
                stubBlitElement(gnetumFastBlit, tex, null), false, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        assertFalse(resFullChecker.replaced(), "Full-screen checkerboard must fall back to full-screen");
        assertEquals(GnetumSparseCompositeController.FallbackReason.EXCEEDS_COVERAGE_CUTOFF, resFullChecker.fallbackReason());

        // Case C: Rapid resize & texture close oscillation (auto-evicts closed textures without leaks).
        for (int iter = 0; iter < 12; iter++) {
            int w = (iter % 2 == 0) ? M4_WIDTH : 1920;
            int h = (iter % 2 == 0) ? M4_HEIGHT : 1080;
            int scale = (iter % 2 == 0) ? 4 : 3;
            StubGpuTexture temp = new StubGpuTexture("gnetum_back / Color", w, h);
            recordSimpleQuadInto(temp, w, h, scale, 10, 10, 60, 30, null);
            var res = GnetumSparseCompositeController.evaluateComposite(
                    stubBlitElement(gnetumFastBlit, temp, null), false, w, h, scale);
            assertTrue(res.replaced());
            temp.close();
        }
    }

    @Test
    void gnetumAbsentBehaviorAndMixinPluginGating() {
        String base = "org.aurora.borealium.mixin";
        List<String> gnetumMixins = List.of(
                base + ".renderopt.GameRendererMainTargetFieldAccessor",
                base + ".renderopt.GnetumCommandEncoderMixin",
                base + ".renderopt.GnetumGuiRendererMixin"
        );
        Set<String> noMods = Set.of();
        Set<String> sodiumOnly = Set.of(BorealiumMixinPlugin.SODIUM_MOD_ID);
        Set<String> polydiumAndSodium = Set.of(BorealiumMixinPlugin.POLYDIUM_MOD_ID, BorealiumMixinPlugin.SODIUM_MOD_ID);
        Set<String> gnetumOnly = Set.of(BorealiumMixinPlugin.GNETUM_MOD_ID);
        Set<String> oneClientWithGnetum = Set.of(
                BorealiumMixinPlugin.POLYDIUM_MOD_ID,
                BorealiumMixinPlugin.SODIUM_MOD_ID,
                BorealiumMixinPlugin.GNETUM_MOD_ID);

        for (String mixin : gnetumMixins) {
            assertFalse(BorealiumMixinPlugin.shouldApplyMixin(mixin, noMods::contains),
                    "Must gate OFF when gnetum is absent (vanilla): " + mixin);
            assertFalse(BorealiumMixinPlugin.shouldApplyMixin(mixin, sodiumOnly::contains),
                    "Must gate OFF when gnetum is absent (sodium): " + mixin);
            assertFalse(BorealiumMixinPlugin.shouldApplyMixin(mixin, polydiumAndSodium::contains),
                    "Must gate OFF when gnetum is absent (polydium+sodium): " + mixin);
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, gnetumOnly::contains),
                    "Must apply when gnetum is loaded standalone: " + mixin);
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, oneClientWithGnetum::contains),
                    "Must apply when gnetum is loaded alongside polydium+sodium: " + mixin);
        }

        // Without Gnetum JAR on classpath (and no test pipeline override), FAST_BLIT cleanly falls back
        // with PIPELINE_UNAVAILABLE and never throws NoClassDefFoundError.
        GnetumSparseCompositeController.resetForTesting();
        StubGpuTexture tex = new StubGpuTexture("gnetum_front / Color", M4_WIDTH, M4_HEIGHT);
        recordSimpleQuadInto(tex, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE, 337, 509, 519, 531, null);
        var resNoGnetum = GnetumSparseCompositeController.evaluateComposite(
                stubBlitElement(gnetumFastBlit, tex, null), false, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        assertFalse(resNoGnetum.replaced());
        assertEquals(GnetumSparseCompositeController.FallbackReason.PIPELINE_UNAVAILABLE, resNoGnetum.fallbackReason());
    }

    // ---- Test helpers ----

    private void assertInvalidElementTriggersFallback(StubGpuTexture tex, GuiElementRenderState badElement) {
        GnetumSparseCompositeController.onClearColor(tex, TRANSPARENT_BLACK);
        GnetumSparseCompositeController.beginGuiRender(tex, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        RecordingVertexConsumer sink = new RecordingVertexConsumer();
        VertexConsumer wrapped = GnetumSparseCompositeController.beginTrackingElement(sink, badElement);
        badElement.buildVertices(wrapped);
        GnetumSparseCompositeController.endTrackingElement();
        GnetumSparseCompositeController.endGuiRender();

        var res = GnetumSparseCompositeController.evaluateComposite(
                stubBlitElement(gnetumFastBlit, tex, null), false, M4_WIDTH, M4_HEIGHT, M4_GUI_SCALE);
        assertFalse(res.replaced(), "Invalid/unknown element must trigger full-screen fallback");
        assertEquals(GnetumSparseCompositeController.FallbackReason.FALLBACK_FLAGGED, res.fallbackReason());
    }

    private void recordSimpleQuadInto(
            StubGpuTexture tex,
            int winW,
            int winH,
            int guiScale,
            float x0,
            float y0,
            float x1,
            float y1,
            ScreenRectangle scissor) {
        GnetumSparseCompositeController.onClearColor(tex, TRANSPARENT_BLACK);
        GnetumSparseCompositeController.beginGuiRender(tex, winW, winH, guiScale);
        emitQuadElement(standardGuiQuadPipeline, x0, y0, x1, y1, scissor);
        GnetumSparseCompositeController.endGuiRender();
    }

    private void emitQuadElement(
            RenderPipeline pipeline,
            float x0,
            float y0,
            float x1,
            float y1,
            ScreenRectangle scissor) {
        GuiElementRenderState elem = new StubElement(pipeline, scissor, vc -> emitRawQuad(vc, x0, y0, x1, y1));
        RecordingVertexConsumer sink = new RecordingVertexConsumer();
        VertexConsumer wrapped = GnetumSparseCompositeController.beginTrackingElement(sink, elem);
        elem.buildVertices(wrapped);
        GnetumSparseCompositeController.endTrackingElement();
    }

    private static void emitRawQuad(VertexConsumer vc, float x0, float y0, float x1, float y1) {
        vc.addVertex(x0, y0, 0.0f).setUv(0.0f, 0.0f);
        vc.addVertex(x0, y1, 0.0f).setUv(0.0f, 1.0f);
        vc.addVertex(x1, y1, 0.0f).setUv(1.0f, 1.0f);
        vc.addVertex(x1, y0, 0.0f).setUv(1.0f, 0.0f);
    }

    private static GuiElementRenderState stubBlitElement(
            RenderPipeline pipeline,
            StubGpuTexture tex,
            ScreenRectangle scissor) {
        TextureSetup setup = TextureSetup.singleTexture(new StubGpuTextureView(tex), null);
        return new StubElement(pipeline, setup, scissor, vc -> {});
    }

    private static RenderPipeline stubPipeline(String namespace, String path, PrimitiveTopology topology) {
        return new StubRenderPipeline(
                Identifier.fromNamespaceAndPath(namespace, path),
                topology,
                DefaultVertexFormat.POSITION_TEX);
    }

    private static final class StubRenderPipeline extends RenderPipeline {
        StubRenderPipeline(Identifier location, PrimitiveTopology topology, VertexFormat format) {
            super(
                    location,
                    new EnumMap<>(ShaderType.class),
                    null,
                    List.of(),
                    new ColorTargetState[0],
                    DepthStencilState.DEFAULT,
                    PolygonMode.FILL,
                    false,
                    new VertexFormat[]{format},
                    topology,
                    0,
                    0);
        }
    }

    private static final class StubGpuTexture implements GpuTexture {
        private final String label;
        private final int width;
        private final int height;
        private boolean closed;

        StubGpuTexture(String label, int width, int height) {
            this.label = label;
            this.width = width;
            this.height = height;
        }

        @Override
        public int getWidth(int mipLevel) {
            return Math.max(1, width >> mipLevel);
        }

        @Override
        public int getHeight(int mipLevel) {
            return Math.max(1, height >> mipLevel);
        }

        @Override
        public int getDepthOrLayers() {
            return 1;
        }

        @Override
        public int getMipLevels() {
            return 1;
        }

        @Override
        public GpuFormat getFormat() {
            return GpuFormat.RGBA8_UNORM;
        }

        @Override
        public int usage() {
            return USAGE_TEXTURE_BINDING | USAGE_RENDER_ATTACHMENT;
        }

        @Override
        public String getLabel() {
            return label;
        }

        @Override
        public boolean isClosed() {
            return closed;
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private static final class StubGpuTextureView implements GpuTextureView {
        private final StubGpuTexture texture;
        private boolean closed;

        StubGpuTextureView(StubGpuTexture texture) {
            this.texture = texture;
        }

        @Override
        public boolean isClosed() {
            return closed || texture.isClosed();
        }

        @Override
        public GpuTexture texture() {
            return texture;
        }

        @Override
        public int baseMipLevel() {
            return 0;
        }

        @Override
        public int mipLevels() {
            return 1;
        }

        @Override
        public int getWidth(int mipLevel) {
            return texture.getWidth(mipLevel);
        }

        @Override
        public int getHeight(int mipLevel) {
            return texture.getHeight(mipLevel);
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private static final class StubElement implements GuiElementRenderState {
        private final RenderPipeline pipeline;
        private final TextureSetup setup;
        private final ScreenRectangle scissor;
        private final java.util.function.Consumer<VertexConsumer> emitter;

        StubElement(RenderPipeline pipeline, ScreenRectangle scissor, java.util.function.Consumer<VertexConsumer> emitter) {
            this(pipeline, TextureSetup.noTexture(), scissor, emitter);
        }

        StubElement(
                RenderPipeline pipeline,
                TextureSetup setup,
                ScreenRectangle scissor,
                java.util.function.Consumer<VertexConsumer> emitter) {
            this.pipeline = pipeline;
            this.setup = setup;
            this.scissor = scissor;
            this.emitter = emitter;
        }

        @Override
        public void buildVertices(VertexConsumer consumer) {
            emitter.accept(consumer);
        }

        @Override
        public RenderPipeline pipeline() {
            return pipeline;
        }

        @Override
        public TextureSetup textureSetup() {
            return setup;
        }

        @Override
        public ScreenRectangle scissorArea() {
            return scissor;
        }

        @Override
        public ScreenRectangle bounds() {
            return new ScreenRectangle(0, 0, 857, 531);
        }
    }

    private record Vertex(float x, float y, float z, float u, float v) {}

    private static final class RecordingVertexConsumer implements VertexConsumer {
        final List<Vertex> vertices = new ArrayList<>();
        private float pendingX;
        private float pendingY;
        private float pendingZ;
        private boolean hasPending;

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            if (hasPending) {
                vertices.add(new Vertex(pendingX, pendingY, pendingZ, 0.0f, 0.0f));
            }
            pendingX = x;
            pendingY = y;
            pendingZ = z;
            hasPending = true;
            return this;
        }

        @Override
        public VertexConsumer setColor(int r, int g, int b, int a) {
            return this;
        }

        @Override
        public VertexConsumer setColor(int color) {
            return this;
        }

        @Override
        public VertexConsumer setUv(float u, float v) {
            if (hasPending) {
                vertices.add(new Vertex(pendingX, pendingY, pendingZ, u, v));
                hasPending = false;
            }
            return this;
        }

        @Override
        public VertexConsumer setUv1(int u, int v) {
            return this;
        }

        @Override
        public VertexConsumer setUv2(int u, int v) {
            return this;
        }

        @Override
        public VertexConsumer setUv3(float u, float v) {
            return this;
        }

        @Override
        public VertexConsumer setNormal(float x, float y, float z) {
            return this;
        }

        @Override
        public VertexConsumer setLineWidth(float width) {
            return this;
        }
    }
}
