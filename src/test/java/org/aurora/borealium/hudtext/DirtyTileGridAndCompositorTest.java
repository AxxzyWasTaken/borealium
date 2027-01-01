package org.aurora.borealium.hudtext;

import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.font.TextRenderable;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.state.gui.BlitRenderState;
import net.minecraft.client.renderer.state.gui.GlyphRenderState;
import org.joml.Matrix3x2f;
import org.joml.Matrix4fc;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class DirtyTileGridAndCompositorTest {

    @Test
    void emptyGridProducesZeroRects() {
        DirtyTileGrid grid = new DirtyTileGrid();
        grid.reset(1920, 1080);
        assertTrue(grid.isEmpty());
        assertEquals(0, grid.occupiedTileCount());

        List<DirtyTileGrid.PixelRect> out = new ArrayList<>();
        grid.buildMergedRects(out);
        assertTrue(out.isEmpty());
    }

    @Test
    void sparseHudProducesMinimalDisjointTightQuadsWithExactCover() {
        int fbW = 1920;
        int fbH = 1080;
        int guiScale = 3; // GUI space 640x360

        DirtyTileGrid grid = new DirtyTileGrid();
        grid.reset(fbW, fbH);

        // Hotbar bottom-center: [229, 411) x [338, 360)
        grid.markGuiRect(229, 338, 411, 360, guiScale);
        // Top-left F3 block: [2, 210) x [2, 120)
        grid.markGuiRect(2, 2, 210, 120, guiScale);
        // Top-right F3 block: [450, 638) x [2, 90)
        grid.markGuiRect(450, 2, 638, 90, guiScale);
        // Bottom-left chat box: [4, 240) x [260, 320)
        grid.markGuiRect(4, 260, 240, 320, guiScale);

        List<DirtyTileGrid.PixelRect> rects = new ArrayList<>();
        grid.buildMergedRects(rects);

        // Four disjoint rectangular HUD islands -> exactly 4 merged quads!
        assertEquals(4, rects.size(), "Expected 4 tight merged rects for 4 disjoint HUD islands, got " + rects);

        long coveredPixels = rects.stream().mapToLong(DirtyTileGrid.PixelRect::areaPixels).sum();
        long fullScreenPixels = (long) fbW * fbH;
        assertTrue(
                coveredPixels < fullScreenPixels / 2,
                "Sparse HUD merged quads should cover well under 50% of screen area (covered="
                        + coveredPixels + " / " + fullScreenPixels + ")");

        assertExactDisjointTileCover(grid, rects);
    }

    @Test
    void realGlyphRenderStateMarksTightTransformedTilesWithoutMarkingAllDirty() {
        // Regression test for H3: vanilla MC 26.3 GlyphRenderState.bounds() returns null!
        DirtyTileGrid grid = new DirtyTileGrid();
        grid.reset(3456, 2234); // MacBook Pro 16" Retina native
        int guiScale = 4;

        TextRenderable glyphQuad = new StubRectRenderable(0.0f, 0.0f, 6.0f, 8.0f);
        Matrix3x2f translatedPose = new Matrix3x2f().translation(10.0f, 12.0f);
        GlyphRenderState glyph = new GlyphRenderState(translatedPose, glyphQuad, null);
        assertNull(glyph.bounds(), "Verify MC 26.3 GlyphRenderState.bounds() is indeed null");

        OffscreenHudCompositor.markElementDirtyTiles(glyph, grid, guiScale);
        assertFalse(grid.isAllDirty(), "GlyphRenderState MUST NOT trigger markAll() full-screen fallback!");
        assertFalse(grid.isEmpty());

        // Scissored transformed glyph (scaled 2x at (100, 100), clipped to [100, 104) x [100, 106))
        Matrix3x2f scaledPose = new Matrix3x2f().translation(100.0f, 100.0f).scale(2.0f, 2.0f);
        ScreenRectangle scissor = new ScreenRectangle(100, 100, 4, 6);
        GlyphRenderState clippedGlyph = new GlyphRenderState(scaledPose, glyphQuad, scissor);
        OffscreenHudCompositor.markElementDirtyTiles(clippedGlyph, grid, guiScale);

        assertFalse(grid.isAllDirty());
        List<DirtyTileGrid.PixelRect> rects = new ArrayList<>();
        grid.buildMergedRects(rects);
        assertEquals(2, rects.size(), "Two distant glyphs must emit 2 tiny tight rects, got " + rects);
        long totalArea = rects.stream().mapToLong(DirtyTileGrid.PixelRect::areaPixels).sum();
        assertTrue(totalArea < 10_000L, "Two small glyphs must cover < 10k px, not 7.7M px (got " + totalArea + ")");
        assertExactDisjointTileCover(grid, rects);
    }

    @Test
    void nullBoundsItemAtlasBlitMarksTightTransformedTilesWithoutMarkingAllDirty() {
        // Regression test for B2: MC 26.3 GuiRenderer.submitBlitFromItemAtlas passes bounds=null!
        DirtyTileGrid grid = new DirtyTileGrid();
        grid.reset(3456, 2234); // MacBook Pro 16" Retina native
        int guiScale = 4;

        // Hotbar item 16x16 blit at (360, 536) with bounds == null
        BlitRenderState itemBlit = new BlitRenderState(
                RenderPipelines.GUI_TEXTURED_PREMULTIPLIED_ALPHA,
                TextureSetup.noTexture(),
                new Matrix3x2f(),
                360, 536, 376, 552,
                0.0f, 0.0625f, 1.0f, 0.9375f,
                0xFFFFFFFF,
                null,
                null);
        assertNull(itemBlit.bounds(), "Verify BlitRenderState constructed with null bounds");

        OffscreenHudCompositor.markElementDirtyTiles(itemBlit, grid, guiScale);
        assertFalse(grid.isAllDirty(), "Null-bounds item BlitRenderState MUST NOT trigger markAll()!");
        assertFalse(grid.isEmpty());

        List<DirtyTileGrid.PixelRect> rects = new ArrayList<>();
        grid.buildMergedRects(rects);
        assertEquals(1, rects.size());
        long area = rects.get(0).areaPixels();
        assertTrue(area <= 64L * 64L * 2L, "Single 16x16 GUI item at scale 4 must stay tight, got area=" + area);
        assertExactDisjointTileCover(grid, rects);
    }

    @Test
    void oddResolutionsAndOddGuiScalesMissZeroEdgePixels() {
        int[][] cases = {
                {1921, 1081, 3},
                {1365, 767, 2},
                {17, 17, 1},
                {33, 31, 3},
                {1, 1, 1},
                {3456, 2234, 4}, // MacBook Pro 16" Retina native
                {2561, 1441, 3}
        };

        DirtyTileGrid grid = new DirtyTileGrid();
        List<DirtyTileGrid.PixelRect> rects = new ArrayList<>();

        for (int[] c : cases) {
            int fbW = c[0];
            int fbH = c[1];
            int guiScale = c[2];
            grid.reset(fbW, fbH);

            // Mark top-left pixel, center pixel, and exact bottom-right edge pixel
            grid.markPixelRect(0, 0, 1, 1);
            grid.markPixelRect(fbW / 2, fbH / 2, Math.min(fbW, fbW / 2 + 1), Math.min(fbH, fbH / 2 + 1));
            grid.markPixelRect(fbW - 1, fbH - 1, fbW, fbH);

            grid.buildMergedRects(rects);
            assertFalse(rects.isEmpty(), "Must emit rects for " + fbW + "x" + fbH);
            assertExactDisjointTileCover(grid, rects);

            // Verify exact bottom-right pixel (fbW-1, fbH-1) is covered with u1==1.0f, v1==0.0f
            DirtyTileGrid.PixelRect br = rects.stream()
                    .filter(r -> r.px0() <= fbW - 1 && r.px1() == fbW && r.py0() <= fbH - 1 && r.py1() == fbH)
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Missing bottom-right edge pixel for " + fbW + "x" + fbH));

            assertEquals(1.0f, br.u1(fbW), 1e-6f);
            assertEquals(0.0f, br.v1(fbH), 1e-6f);
            assertEquals((float) fbW / (float) guiScale, br.guiX1(guiScale), 1e-5f);
            assertEquals((float) fbH / (float) guiScale, br.guiY1(guiScale), 1e-5f);

            // Verify exact top-left pixel (0, 0) is covered with u0==0.0f, v0==1.0f
            DirtyTileGrid.PixelRect tl = rects.stream()
                    .filter(r -> r.px0() == 0 && r.py0() == 0 && r.px1() >= 1 && r.py1() >= 1)
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Missing top-left pixel for " + fbW + "x" + fbH));
            assertEquals(0.0f, tl.u0(fbW), 1e-6f);
            assertEquals(1.0f, tl.v0(fbH), 1e-6f);
            assertEquals(0.0f, tl.guiX0(guiScale), 1e-6f);
            assertEquals(0.0f, tl.guiY0(guiScale), 1e-6f);
        }
    }

    @Test
    void markAllFallbackAndCheckerboardFragmentationCapStayDisjointAndComplete() {
        DirtyTileGrid grid = new DirtyTileGrid();
        List<DirtyTileGrid.PixelRect> rects = new ArrayList<>();

        // markAll() produces exactly 1 full-screen rect
        grid.reset(1921, 1081);
        grid.markAll();
        assertTrue(grid.isAllDirty());
        grid.buildMergedRects(rects);
        assertEquals(1, rects.size());
        assertEquals(new DirtyTileGrid.PixelRect(0, 0, 1921, 1081), rects.get(0));

        // Checkerboard exceeding MAX_MERGED_QUADS collapses safely to 1 tight bounding box
        grid.reset(1024, 1024); // 64x64 tiles
        for (int ty = 4; ty < 36; ty++) {
            for (int tx = 4; tx < 36; tx++) {
                if (((tx + ty) & 1) == 0) {
                    grid.markPixelRect(tx * 16, ty * 16, tx * 16 + 1, ty * 16 + 1);
                }
            }
        }
        grid.buildMergedRects(rects);
        assertEquals(1, rects.size(), "Fragmented checkerboard must collapse to 1 tight bounding box");
        assertEquals(new DirtyTileGrid.PixelRect(4 * 16, 4 * 16, 36 * 16, 36 * 16), rects.get(0));
    }

    @Test
    void adaptivePaceGateAndPhasePreservingPacingPreventLowFpsLossAndAliasing() {
        long interval120Hz = 1_000_000_000L / 120L; // 8.333ms

        // <= 120 FPS (8.33ms) and 144 FPS (6.94ms) stay disengaged (zero offscreen overhead)
        assertFalse(OffscreenHudCompositor.updatePaceGate(false, 16_666_666L, interval120Hz)); // 60 FPS
        assertFalse(OffscreenHudCompositor.updatePaceGate(false, 8_333_333L, interval120Hz));  // 120 FPS
        assertFalse(OffscreenHudCompositor.updatePaceGate(false, 6_944_444L, interval120Hz));  // 144 FPS

        // >= 200 FPS (5.0ms = 60% of 8.33ms) engages
        assertTrue(OffscreenHudCompositor.updatePaceGate(false, 4_900_000L, interval120Hz));   // ~204 FPS

        // Hysteresis holds at 180 FPS (5.55ms < 75% of 8.33ms) once engaged, disengages at 150 FPS (6.67ms)
        assertTrue(OffscreenHudCompositor.updatePaceGate(true, 5_555_555L, interval120Hz));    // 180 FPS
        assertFalse(OffscreenHudCompositor.updatePaceGate(true, 6_666_666L, interval120Hz));   // 150 FPS

        // Simulate 1 second at 200 FPS (5ms frame step) with phase-preserving pacing:
        // Without phase preservation, redraws alias to every 2nd frame = 100 Hz;
        // With phase preservation, redraws hit ~120 Hz accurately!
        long lastRedraw = 0L;
        int redraws = 0;
        long frameStep = 5_000_000L; // 200 FPS
        for (int f = 1; f <= 200; f++) {
            long now = f * frameStep;
            if (lastRedraw == 0L || (now - lastRedraw) >= interval120Hz) {
                boolean wasTimed = lastRedraw != 0L;
                lastRedraw = OffscreenHudCompositor.advanceRedrawTimestamp(lastRedraw, now, interval120Hz, wasTimed);
                redraws++;
            }
        }
        assertTrue(redraws >= 118 && redraws <= 122,
                "Expected ~120 Hz phase-locked redraws at 200 FPS, got " + redraws);

        // Low-reuse cooldown check (S1): continuous F3/locator yaw churn triggers cooldown bypass
        assertTrue(OffscreenHudCompositor.shouldEnterLowReuseCooldown(16, 0));
        assertTrue(OffscreenHudCompositor.shouldEnterLowReuseCooldown(16, 3));
        assertFalse(OffscreenHudCompositor.shouldEnterLowReuseCooldown(16, 4));
        assertFalse(OffscreenHudCompositor.shouldEnterLowReuseCooldown(16, 12));
        assertFalse(OffscreenHudCompositor.shouldEnterLowReuseCooldown(15, 0));

        // Regression test: closing a low-reuse window on a COMPOSITE_CACHED frame (e.g. 15 misses + 1 hit)
        // must arm cooldown for the NEXT frame WITHOUT clearing hasValidCache on the current frame!
        OffscreenHudCompositor comp = new OffscreenHudCompositor(() -> 1_000_000L);
        comp.beginRedrawMeshBuild(1920, 1080, 3);
        comp.buildRedrawTiles(false);
        comp.commitRedrawResult();
        assertTrue(comp.hasValidCache());

        for (int i = 0; i < OffscreenHudCompositor.REUSE_WINDOW_FRAMES - 1; i++) {
            comp.recordReuseOutcome(false);
        }
        assertEquals(0, comp.lowReuseCooldownFrames());
        // 16th frame is a cache hit -> total hits = 1 (< 4) -> arms cooldown, keeps current frame's cache valid!
        comp.recordReuseOutcome(true);
        assertEquals(OffscreenHudCompositor.LOW_REUSE_COOLDOWN_FRAMES, comp.lowReuseCooldownFrames());
        assertTrue(comp.hasValidCache(),
                "Closing a low-reuse window on a reused frame must NOT blank the current frame by clearing hasValidCache");
    }

    @Test
    void compositorFrameModeAndMixinHandshakeGate() {
        long interval120Hz = 1_000_000_000L / 120L;

        // Disabled, ineligible (screen open), or below pace threshold -> BYPASS
        assertEquals(
                OffscreenHudCompositor.FrameMode.BYPASS,
                OffscreenHudCompositor.decideFrameMode(false, true, true, true, true, false, 10_000L, 5_000L, interval120Hz));
        assertEquals(
                OffscreenHudCompositor.FrameMode.BYPASS,
                OffscreenHudCompositor.decideFrameMode(true, false, true, true, true, false, 10_000L, 5_000L, interval120Hz));
        assertEquals(
                OffscreenHudCompositor.FrameMode.BYPASS,
                OffscreenHudCompositor.decideFrameMode(true, true, false, true, true, false, 10_000L, 5_000L, interval120Hz));

        // Unverified mixin handshake MUST NOT enter COMPOSITE_CACHED
        assertEquals(
                OffscreenHudCompositor.FrameMode.REDRAW_OFFSCREEN,
                OffscreenHudCompositor.decideFrameMode(true, true, true, false, true, false, 2_000_000L, 1_000_000L, interval120Hz));

        // Warm cache, verified handshake, unchanged state, within 120Hz budget -> COMPOSITE_CACHED
        assertEquals(
                OffscreenHudCompositor.FrameMode.COMPOSITE_CACHED,
                OffscreenHudCompositor.decideFrameMode(true, true, true, true, true, false, 3_000_000L, 1_000_000L, interval120Hz));

        // State changed -> 0-latency REDRAW_OFFSCREEN
        assertEquals(
                OffscreenHudCompositor.FrameMode.REDRAW_OFFSCREEN,
                OffscreenHudCompositor.decideFrameMode(true, true, true, true, true, true, 1_000_001L, 1_000_000L, interval120Hz));

        // Instance handshake verification & failure latch
        OffscreenHudCompositor comp = new OffscreenHudCompositor(() -> 1_000L);
        assertFalse(comp.isHandshakeReadyForReuse());
        comp.markRenderHookSeen();
        assertFalse(comp.isHandshakeReadyForReuse());
        comp.markSplitWrapperConfirmed();
        assertTrue(comp.isHandshakeReadyForReuse());
        comp.latchHandshakeFailure("test-missing-hook");
        assertTrue(comp.isHandshakeFailed());
        assertFalse(comp.isHandshakeReadyForReuse());
    }

    @Test
    void hudTargetHzClampsToMinimum60HzToPreventFrozenAnimations() {
        int prev = HudTextConfig.hudTargetHz();
        try {
            HudTextConfig.setHudTargetHz(0);
            assertEquals(HudTextConfig.MIN_HUD_TARGET_HZ, HudTextConfig.hudTargetHz());
            assertEquals(60, HudTextConfig.hudTargetHz());
            HudTextConfig.setHudTargetHz(15);
            assertEquals(60, HudTextConfig.hudTargetHz());
            HudTextConfig.setHudTargetHz(240);
            assertEquals(240, HudTextConfig.hudTargetHz());
        } finally {
            HudTextConfig.setHudTargetHz(prev);
        }
    }

    @Test
    void pipelineOffscreenSafetyRejectsSceneDependentAndUnknownOpaqueBlends() {
        // Safe pipelines: standard TRANSLUCENT, premultiplied alpha, and whitelisted alpha=1.0 opaque background
        assertTrue(OffscreenHudCompositor.isOffscreenSafePipeline(RenderPipelines.GUI));
        assertTrue(OffscreenHudCompositor.isOffscreenSafePipeline(RenderPipelines.GUI_TEXTURED));
        assertTrue(OffscreenHudCompositor.isOffscreenSafePipeline(RenderPipelines.GUI_TEXTURED_PREMULTIPLIED_ALPHA));
        assertTrue(OffscreenHudCompositor.isOffscreenSafePipeline(RenderPipelines.GUI_TEXT));
        assertTrue(OffscreenHudCompositor.isOffscreenSafePipeline(RenderPipelines.GUI_OPAQUE_TEXTURED_BACKGROUND));

        // Unsafe scene-dependent blend pipelines AND non-whitelisted blend-less opaque pipelines
        assertFalse(OffscreenHudCompositor.isOffscreenSafePipeline(RenderPipelines.CROSSHAIR));
        assertFalse(OffscreenHudCompositor.isOffscreenSafePipeline(RenderPipelines.GUI_INVERT));
        assertFalse(OffscreenHudCompositor.isOffscreenSafePipeline(RenderPipelines.GUI_NAUSEA_OVERLAY));
        assertFalse(OffscreenHudCompositor.isOffscreenSafePipeline(RenderPipelines.VIGNETTE));
        assertFalse(OffscreenHudCompositor.isOffscreenSafePipeline(RenderPipelines.SOLID_BLOCK));
        assertFalse(OffscreenHudCompositor.isOffscreenSafePipeline(null));
    }

    @Test
    void hudStateSnapshotDetectsEveryGameplayStateMutationIncludingCameraAnchoredHud() {
        HudStateSnapshot a = new HudStateSnapshot();
        HudStateSnapshot b = new HudStateSnapshot();
        a.fbWidth = 1920;
        a.fbHeight = 1080;
        a.guiScale = 3;
        a.selectedSlot = 0;
        a.healthBits = Float.floatToRawIntBits(20.0f);
        a.invalidationEpoch = 1L;
        b.copyFrom(a);
        assertTrue(a.matches(b));

        // Hotbar change
        b.selectedSlot = 1;
        assertFalse(a.matches(b));
        b.copyFrom(a);

        // Damage flash / hurtTime
        b.hurtTime = 10;
        assertFalse(a.matches(b));
        b.copyFrom(a);

        // Attack indicator progress
        b.attackStrengthBits = Float.floatToRawIntBits(0.5f);
        assertFalse(a.matches(b));
        b.copyFrom(a);

        // Explicit chat / title invalidation epoch
        b.invalidationEpoch = 2L;
        assertFalse(a.matches(b));
        b.copyFrom(a);

        // Debug screen toggle (F3)
        b.debugFlags = 1;
        assertFalse(a.matches(b));
        b.copyFrom(a);

        // Camera yaw mutation while locator bar / F3 is active
        b.cameraAnchoredHudActive = true;
        b.quantizedYaw = 45;
        assertFalse(a.matches(b));
        b.copyFrom(a);

        // Tab list pressed
        b.tabListDown = true;
        assertFalse(a.matches(b));
    }

    private static final class StubRectRenderable implements TextRenderable {
        private final float left, top, right, bottom;

        StubRectRenderable(float left, float top, float right, float bottom) {
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }

        @Override
        public void render(Matrix4fc pose, VertexConsumer consumer, int packedLight, boolean flat) {}

        @Override
        public RenderType renderType(Font.DisplayMode displayMode) { return null; }

        @Override
        public GpuTextureView textureView() { return null; }

        @Override
        public RenderPipeline guiPipeline() { return RenderPipelines.GUI_TEXT; }

        @Override public float left() { return left; }
        @Override public float top() { return top; }
        @Override public float right() { return right; }
        @Override public float bottom() { return bottom; }
    }

    /**
     * Exhaustively verifies on tile granularity that:
     * 1. Every rect stays within [0, fbWidth] x [0, fbHeight] with non-empty area.
     * 2. No two emitted rects overlap (strictly disjoint -> zero double-blending).
     * 3. Every occupied tile is covered by exactly 1 rect, and zero unoccupied tiles are covered.
     */
    private static void assertExactDisjointTileCover(DirtyTileGrid grid, List<DirtyTileGrid.PixelRect> rects) {
        int tilesX = grid.tilesX();
        int tilesY = grid.tilesY();
        int[] coverCount = new int[tilesX * tilesY];

        for (DirtyTileGrid.PixelRect r : rects) {
            assertTrue(r.px0() >= 0 && r.py0() >= 0, "Negative rect origin: " + r);
            assertTrue(r.px1() <= grid.fbWidth() && r.py1() <= grid.fbHeight(), "Out-of-bounds rect: " + r);
            assertTrue(r.px1() > r.px0() && r.py1() > r.py0(), "Empty rect: " + r);
            assertEquals(0, r.px0() % DirtyTileGrid.TILE_SIZE, "px0 must be tile-aligned: " + r);
            assertEquals(0, r.py0() % DirtyTileGrid.TILE_SIZE, "py0 must be tile-aligned: " + r);

            int tx0 = r.px0() >>> DirtyTileGrid.TILE_SHIFT;
            int ty0 = r.py0() >>> DirtyTileGrid.TILE_SHIFT;
            int tx1 = (r.px1() - 1) >>> DirtyTileGrid.TILE_SHIFT;
            int ty1 = (r.py1() - 1) >>> DirtyTileGrid.TILE_SHIFT;

            for (int ty = ty0; ty <= ty1; ty++) {
                for (int tx = tx0; tx <= tx1; tx++) {
                    int idx = ty * tilesX + tx;
                    coverCount[idx]++;
                    assertEquals(1, coverCount[idx], "Overlapping rects at tile (" + tx + "," + ty + "): " + rects);
                }
            }
        }

        for (int ty = 0; ty < tilesY; ty++) {
            for (int tx = 0; tx < tilesX; tx++) {
                boolean occupied = grid.isTileOccupied(tx, ty);
                int count = coverCount[ty * tilesX + tx];
                assertEquals(
                        occupied ? 1 : 0,
                        count,
                        "Tile (" + tx + "," + ty + ") occupied=" + occupied + " but covered=" + count);
            }
        }
    }
}
