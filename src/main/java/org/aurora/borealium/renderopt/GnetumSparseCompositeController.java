package org.aurora.borealium.renderopt;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.state.WindowRenderState;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import net.minecraft.resources.Identifier;
import org.aurora.borealium.mixin.renderopt.GameRendererMainTargetFieldAccessor;
import org.aurora.borealium.telemetry.BenchTelemetry;
import org.joml.Vector4fc;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Coordinates Wave 9B-2 (Gnetum sparse / occupied-tile HUD compositing).
 *
 * <p>Tracks occupied 32x32 physical-pixel tiles per Gnetum FBO {@link GpuTexture} identity across
 * Gnetum's double-buffered {@code gnetum_back}/{@code gnetum_front} swap and multi-pass caching
 * cycles. When Gnetum composites its cached HUD FBO onto the main framebuffer, replaces the
 * full-screen composite draw ({@code gnetum:fast_blit_pipeline}, {@code gnetum:blit_pipeline},
 * {@code gnetum:quad_fast_blit_pipeline}, or {@code gnetum:quad_blit_pipeline}) with a single
 * disjoint sparse-quad draw using Gnetum's exact {@code QUAD_FAST_BLIT}/{@code QUAD_BLIT} pipeline,
 * exact sampler, exact blend state, and bit-identical UVs.</p>
 *
 * <p>Safety invariants — falls back to Gnetum's unmodified full-screen draw on ANY uncertainty:
 * <ul>
 *   <li>Kill-switch {@code -Dborealium.gnetumSparseComposite=false} or Borealium disabled</li>
 *   <li>Active {@code Screen} or {@code Overlay} open</li>
 *   <li>Untracked texture (never observed a clean transparent clear), empty grid, or dimension mismatch</li>
 *   <li>Any non-GuiRenderer render pass (3D hand, panorama, blur, custom mod pass), direct texture
 *       write/copy, or non-transparent clear targeting the Gnetum FBO</li>
 *   <li>Any non-finite, non-2D, projective, or fullscreen-shader element during HUD recording</li>
 *   <li>Occupied coverage exceeding 55% of the framebuffer</li>
 *   <li>Unavailable Gnetum quad pipeline (e.g. reflection mismatch or Gnetum absent)</li>
 * </ul></p>
 */
public final class GnetumSparseCompositeController {
    private static final Logger LOGGER = LoggerFactory.getLogger("borealium-renderopt");

    private static final String GNETUM_NAMESPACE = "gnetum";
    private static final String PATH_FAST_BLIT = "fast_blit_pipeline";
    private static final String PATH_BLIT = "blit_pipeline";
    private static final String PATH_QUAD_FAST_BLIT = "quad_fast_blit_pipeline";
    private static final String PATH_QUAD_BLIT = "quad_blit_pipeline";
    private static final String GNETUM_BLITTER_CLASS = "me.decce.gnetum.FramebufferBlitter";
    private static final String GNETUM_TILED_STATE_CLASS = "me.decce.gnetum.FramebufferBlitter$TiledRenderState";

    /**
     * Consecutive native Gnetum {@code QUAD_FAST_BLIT}/{@code QUAD_BLIT} composite draws with zero
     * full-screen {@code FAST_BLIT}/{@code BLIT} fallbacks required before Borealium disengages
     * its secondary vertex tracking wrapper again.
     */
    static final int NATIVE_TILED_QUIET_DRAWS = 60;

    private static final int MAX_SLOTS = 4;

    private static final class TextureSlot {
        GpuTexture texture;
        final GnetumTileGrid grid = new GnetumTileGrid();
        boolean tracked;
        boolean fallbackFullScreen;
        long lastTouchedSeq;

        void resetForTexture(GpuTexture tex, long seq) {
            this.texture = tex;
            this.grid.reset(0, 0);
            this.tracked = false;
            this.fallbackFullScreen = true;
            this.lastTouchedSeq = seq;
        }

        void clearSlot() {
            this.texture = null;
            this.grid.reset(0, 0);
            this.tracked = false;
            this.fallbackFullScreen = true;
            this.lastTouchedSeq = 0L;
        }
    }

    public enum BlitKind {
        NONE,
        FAST_FULLSCREEN,
        NORMAL_FULLSCREEN,
        FAST_QUAD,
        NORMAL_QUAD
    }

    public enum FallbackReason {
        NONE,
        DISABLED,
        NATIVE_TILED_ACTIVE,
        SCREEN_OR_OVERLAY_ACTIVE,
        MISSING_TEXTURE,
        UNTRACKED,
        FALLBACK_FLAGGED,
        DIMENSION_MISMATCH,
        EMPTY_GRID,
        EXCEEDS_COVERAGE_CUTOFF,
        PIPELINE_UNAVAILABLE
    }

    public record EvaluationResult(
            boolean replaced,
            GuiElementRenderState state,
            FallbackReason fallbackReason,
            int occupiedTiles,
            int totalTiles,
            int mergedQuads,
            float coverageRatio) {}

    private static final TextureSlot[] SLOTS = new TextureSlot[MAX_SLOTS];
    static {
        for (int i = 0; i < MAX_SLOTS; i++) {
            SLOTS[i] = new TextureSlot();
        }
    }

    private static final GnetumTileTrackingConsumer TRACKING_CONSUMER = new GnetumTileTrackingConsumer();

    private static long touchSeq;
    private static TextureSlot activeGuiTrackSlot;
    private static float activeTrackScaleX;
    private static float activeTrackScaleY;
    private static boolean elementTrackingArmed;
    private static GpuTexture activeGuiExecuteDrawRangeTex;

    private static boolean reflectionAttempted;
    private static RenderPipeline cachedQuadFastBlit;
    private static RenderPipeline cachedQuadBlit;
    private static RenderPipeline testQuadFastBlit;
    private static RenderPipeline testQuadBlit;

    private static Boolean nativeTiledBlitterDetected;
    private static Boolean nativeTiledBlitterOverrideForTesting;
    private static boolean fullscreenFallbackObserved;
    private static int consecutiveNativeQuadDraws;

    // Telemetry counters (render-thread updated, volatile reads for /borealium status & benchTelemetry)
    private static volatile long fastBlitCount;
    private static volatile long blitCount;
    private static volatile long quadFastBlitCount;
    private static volatile long quadBlitCount;
    private static volatile long nativeTiledPassthroughs;
    private static volatile long sparseReplacements;
    private static volatile long fullScreenFallbacks;
    private static volatile int lastOccupiedTiles;
    private static volatile int lastTotalTiles;
    private static volatile int lastMergedQuads;
    private static volatile float lastCoverageRatio;
    private static volatile FallbackReason lastFallbackReason = FallbackReason.NONE;
    private static long benchTelemetryLastLogTotal;

    private GnetumSparseCompositeController() {}

    /**
     * Returns whether a {@link GpuTexture} label identifies a Gnetum HUD FBO color attachment
     * ({@code "gnetum_back / Color"} or {@code "gnetum_front / Color"}).
     */
    public static boolean isGnetumFboLabel(String label) {
        if (label == null || label.isEmpty()) {
            return false;
        }
        String lower = label.toLowerCase(Locale.ROOT);
        if (lower.endsWith("/ depth") || lower.contains("depth")) {
            return false;
        }
        return lower.contains("gnetum_back") || lower.contains("gnetum_front");
    }

    /**
     * Classifies a {@link RenderPipeline} as one of Gnetum's four HUD composite pipelines.
     */
    public static BlitKind classifyBlitPipeline(RenderPipeline pipeline) {
        if (pipeline == null) {
            return BlitKind.NONE;
        }
        Identifier loc = pipeline.getLocation();
        if (loc == null || !GNETUM_NAMESPACE.equals(loc.getNamespace())) {
            return BlitKind.NONE;
        }
        String path = loc.getPath();
        if (PATH_FAST_BLIT.equals(path)) {
            return BlitKind.FAST_FULLSCREEN;
        }
        if (PATH_QUAD_FAST_BLIT.equals(path)) {
            cachedQuadFastBlit = pipeline;
            return BlitKind.FAST_QUAD;
        }
        if (PATH_BLIT.equals(path)) {
            return BlitKind.NORMAL_FULLSCREEN;
        }
        if (PATH_QUAD_BLIT.equals(path)) {
            cachedQuadBlit = pipeline;
            return BlitKind.NORMAL_QUAD;
        }
        return BlitKind.NONE;
    }

    /**
     * Called from {@code FrontendCommandEncoder.clearColorTexture} and full-texture
     * {@code clearColorAndDepthTextures}.
     */
    public static void onClearColor(GpuTexture colorTex, Vector4fc clearColor) {
        if (!GnetumSparseConfig.isEnabled() || colorTex == null) {
            return;
        }
        TextureSlot slot = findOrRegisterIfGnetum(colorTex);
        if (slot == null) {
            return;
        }
        if (isTransparentBlack(clearColor)) {
            int w = colorTex.getWidth(0);
            int h = colorTex.getHeight(0);
            if (w > 0 && h > 0) {
                slot.grid.reset(w, h);
                slot.tracked = true;
                slot.fallbackFullScreen = false;
                slot.lastTouchedSeq = ++touchSeq;
                return;
            }
        }
        slot.fallbackFullScreen = true;
        slot.lastTouchedSeq = ++touchSeq;
    }

    /**
     * Called from {@code FrontendCommandEncoder.createRenderPass(RenderPassDescriptor)}.
     * Resets on transparent-black load-clear, and conservatively marks full-screen fallback for
     * any render pass targeting a Gnetum FBO outside {@code GuiRenderer.executeDrawRange}.
     */
    public static void onCreateRenderPass(RenderPassDescriptor descriptor) {
        if (!GnetumSparseConfig.isEnabled() || descriptor == null) {
            return;
        }
        List<RenderPassDescriptor.Attachment<Optional<Vector4fc>>> attachments = descriptor.colorAttachments();
        if (attachments == null || attachments.isEmpty()) {
            return;
        }
        int n = attachments.size();
        for (int i = 0; i < n; i++) {
            RenderPassDescriptor.Attachment<Optional<Vector4fc>> att = attachments.get(i);
            if (att == null || att.textureView() == null) {
                continue;
            }
            GpuTexture tex = att.textureView().texture();
            if (tex == null) {
                continue;
            }
            TextureSlot slot = findOrRegisterIfGnetum(tex);
            if (slot == null) {
                continue;
            }
            Optional<Vector4fc> clearOpt = att.clearValue();
            if (clearOpt != null && clearOpt.isPresent()) {
                if (isTransparentBlack(clearOpt.get())) {
                    int w = tex.getWidth(0);
                    int h = tex.getHeight(0);
                    if (w > 0 && h > 0) {
                        slot.grid.reset(w, h);
                        slot.tracked = true;
                        slot.fallbackFullScreen = false;
                    } else {
                        slot.fallbackFullScreen = true;
                    }
                } else {
                    slot.fallbackFullScreen = true;
                }
            }
            if (activeGuiExecuteDrawRangeTex != tex) {
                // Non-GuiRenderer pass (3D hand, cubeMap panorama, blur, or custom mod direct pass).
                slot.fallbackFullScreen = true;
            }
            slot.lastTouchedSeq = ++touchSeq;
        }
    }

    /**
     * Called from {@code copyTextureToTexture}, {@code writeToTexture}, {@code copyBufferToTexture},
     * and partial-region clears targeting {@code dstTex}.
     */
    public static void onTextureDirectWrite(GpuTexture dstTex) {
        if (!GnetumSparseConfig.isEnabled() || dstTex == null) {
            return;
        }
        TextureSlot slot = findOrRegisterIfGnetum(dstTex);
        if (slot != null) {
            slot.fallbackFullScreen = true;
            slot.lastTouchedSeq = ++touchSeq;
        }
    }

    /**
     * Called at {@code GuiRenderer.render()} HEAD. Reads {@code GameRenderer.mainRenderTarget}
     * directly via field accessor (never calling {@code mainRenderTarget()}, which would trigger
     * Gnetum's {@code onMainRenderTargetAccess} tile poisoning).
     */
    public static void beginGuiRenderFromMinecraft() {
        activeGuiTrackSlot = null;
        elementTrackingArmed = false;
        activeGuiExecuteDrawRangeTex = null;
        if (!GnetumSparseConfig.isEnabled()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.gameRenderer == null) {
            return;
        }
        GameRenderer gr = mc.gameRenderer;
        RenderTarget target = ((GameRendererMainTargetFieldAccessor) (Object) gr).borealium$getMainRenderTargetField();
        if (target == null) {
            return;
        }
        GpuTexture colorTex = target.getColorTexture();
        if (colorTex == null) {
            return;
        }
        WindowRenderState ws = gr.gameRenderState() != null ? gr.gameRenderState().windowRenderState : null;
        int winW = ws != null ? ws.width : 0;
        int winH = ws != null ? ws.height : 0;
        int guiScale = ws != null ? ws.guiScale : 0;
        beginGuiRender(colorTex, winW, winH, guiScale);
    }

    /**
     * Returns whether Gnetum's own native tiled blitter ({@code FramebufferBlitter$TiledRenderState})
     * is present in the loaded Gnetum version (Gnetum 4.8.0+).
     */
    public static boolean isNativeTiledBlitterPresent() {
        Boolean override = nativeTiledBlitterOverrideForTesting;
        if (override != null) {
            return override;
        }
        Boolean cached = nativeTiledBlitterDetected;
        if (cached != null) {
            return cached;
        }
        boolean found = false;
        try {
            Class.forName(
                    GNETUM_TILED_STATE_CLASS,
                    false,
                    GnetumSparseCompositeController.class.getClassLoader());
            found = true;
        } catch (Throwable ignored) {
            found = false;
        }
        nativeTiledBlitterDetected = found;
        return found;
    }

    /**
     * Returns {@code true} when Gnetum's own native tiled blitter ({@code QUAD_FAST_BLIT} /
     * {@code QUAD_BLIT}) is actively handling sparse compositing and no full-screen
     * {@code FAST_BLIT} / {@code BLIT} fallback has been observed, allowing Borealium to skip
     * double-wrapping {@link VertexConsumer} on HUD refreshes.
     */
    public static boolean shouldSkipVertexWrapping() {
        return isNativeTiledBlitterPresent() && !fullscreenFallbackObserved;
    }

    /**
     * Direct testable entry point for beginning a {@code GuiRenderer.render()} pass into {@code colorTex}.
     */
    public static void beginGuiRender(GpuTexture colorTex, int windowWidth, int windowHeight, int guiScale) {
        activeGuiTrackSlot = null;
        elementTrackingArmed = false;
        if (!GnetumSparseConfig.isEnabled() || colorTex == null) {
            return;
        }
        TextureSlot slot = findOrRegisterIfGnetum(colorTex);
        if (slot == null) {
            return;
        }
        slot.lastTouchedSeq = ++touchSeq;

        if (shouldSkipVertexWrapping()) {
            // Gnetum 4.8.0+ already tracks tiles via TileTrackingVertexConsumer and emits
            // TiledRenderState (QUAD_FAST_BLIT): avoid double-wrapping every HUD vertex.
            slot.fallbackFullScreen = true;
            return;
        }

        if (!GnetumSparseConfig.isActive()) {
            // Master toggle is currently off: invalidate so re-enabling later cannot use a stale mask.
            slot.fallbackFullScreen = true;
            return;
        }
        if (!slot.tracked || slot.fallbackFullScreen) {
            return;
        }

        int texW = colorTex.getWidth(0);
        int texH = colorTex.getHeight(0);
        if (texW <= 0 || texH <= 0
                || texW != slot.grid.fbWidth() || texH != slot.grid.fbHeight()
                || windowWidth <= 0 || windowHeight <= 0 || guiScale <= 0) {
            slot.fallbackFullScreen = true;
            return;
        }

        if (texW == windowWidth && texH == windowHeight) {
            // Downscale OFF: physical FBO pixels = GUI coords * guiScale.
            activeTrackScaleX = (float) guiScale;
            activeTrackScaleY = (float) guiScale;
        } else if (windowWidth == texW * guiScale && windowHeight == texH * guiScale) {
            // Downscale ON with exact integer ratio: FBO pixels = GUI coords * 1.
            activeTrackScaleX = 1.0f;
            activeTrackScaleY = 1.0f;
        } else {
            slot.fallbackFullScreen = true;
            return;
        }

        activeGuiTrackSlot = slot;
    }

    /**
     * Called at {@code GuiRenderer.render()} RETURN.
     */
    public static void endGuiRender() {
        if (elementTrackingArmed) {
            endTrackingElement();
        }
        activeGuiTrackSlot = null;
        activeGuiExecuteDrawRangeTex = null;
    }

    /**
     * Called when {@code GuiRenderer.draw()} invokes {@code GameRenderer.processBlurEffect()}.
     */
    public static void onGuiBlur() {
        if (activeGuiTrackSlot != null) {
            activeGuiTrackSlot.fallbackFullScreen = true;
        }
    }

    /**
     * Called at {@code GuiRenderer.executeDrawRange} HEAD.
     */
    public static void beginGuiExecuteDrawRange(RenderTarget target) {
        beginGuiExecuteDrawRangeTexture(target != null ? target.getColorTexture() : null);
    }

    /**
     * Direct texture-level entry point for {@code GuiRenderer.executeDrawRange} HEAD.
     */
    public static void beginGuiExecuteDrawRangeTexture(GpuTexture colorTex) {
        activeGuiExecuteDrawRangeTex = colorTex;
    }

    /**
     * Called at {@code GuiRenderer.executeDrawRange} RETURN.
     */
    public static void endGuiExecuteDrawRange() {
        activeGuiExecuteDrawRangeTex = null;
    }

    /**
     * Fast check used by {@code GnetumGuiRendererMixin} around {@code buildVertices}.
     */
    public static boolean isTrackingActive() {
        TextureSlot slot = activeGuiTrackSlot;
        return slot != null && !slot.fallbackFullScreen;
    }

    /**
     * Wraps {@code delegate} in {@link GnetumTileTrackingConsumer} when recording into a tracked
     * Gnetum FBO. Returns {@code delegate} untouched otherwise.
     */
    public static VertexConsumer beginTrackingElement(VertexConsumer delegate, GuiElementRenderState state) {
        TextureSlot slot = activeGuiTrackSlot;
        if (slot == null || slot.fallbackFullScreen || delegate == null) {
            return delegate;
        }
        if (state == null) {
            slot.fallbackFullScreen = true;
            return delegate;
        }
        RenderPipeline pipeline = state.pipeline();
        if (pipeline == null) {
            slot.fallbackFullScreen = true;
            return delegate;
        }
        PrimitiveTopology topology = pipeline.getPrimitiveTopology();
        if (topology == null) {
            slot.fallbackFullScreen = true;
            return delegate;
        }
        Identifier loc = pipeline.getLocation();
        if (loc != null && loc.getPath().contains("fullscreen")) {
            // Procedural fullscreen shaders can ignore vertex positions entirely.
            slot.fallbackFullScreen = true;
            return delegate;
        }
        List<VertexFormat> bindings = pipeline.getVertexFormatBindings();
        if (bindings != null && !bindings.isEmpty()) {
            VertexFormat vf = bindings.get(0);
            if (vf != null && vf.getElements().isEmpty()) {
                slot.fallbackFullScreen = true;
                return delegate;
            }
        }
        elementTrackingArmed = true;
        return TRACKING_CONSUMER.begin(
                delegate,
                slot.grid,
                topology,
                state.scissorArea(),
                activeTrackScaleX,
                activeTrackScaleY);
    }

    /**
     * Completes tracking of one {@code GuiElementRenderState.buildVertices} call.
     */
    public static void endTrackingElement() {
        if (!elementTrackingArmed) {
            return;
        }
        elementTrackingArmed = false;
        boolean ok = TRACKING_CONSUMER.end();
        if (!ok && activeGuiTrackSlot != null) {
            activeGuiTrackSlot.fallbackFullScreen = true;
        }
    }

    /**
     * Mixin entry point called at {@code GuiRenderer.addElementToMesh} HEAD.
     * Rewrites Gnetum composite draws targeting the main framebuffer into a sparse occupied-tile
     * quad draw when all safety invariants hold; returns {@code state} unmodified otherwise.
     */
    public static GuiElementRenderState rewriteCompositeElement(GuiElementRenderState state) {
        if (state == null || state instanceof GnetumSparseCompositeState) {
            return state;
        }
        if (!GnetumSparseConfig.isEnabled()) {
            return state;
        }
        // Only rewrite when compositing onto the main framebuffer, never while recording into Gnetum's FBO.
        if (activeGuiTrackSlot != null) {
            return state;
        }
        if (classifyBlitPipeline(state.pipeline()) == BlitKind.NONE) {
            return state;
        }
        Minecraft mc = Minecraft.getInstance();
        boolean screenOrOverlayActive = mc != null
                && mc.gui != null
                && (mc.gui.screen() != null || mc.gui.overlay() != null);
        int winW = 0;
        int winH = 0;
        int guiScale = 0;
        if (mc != null && mc.gameRenderer != null
                && mc.gameRenderer.gameRenderState() != null
                && mc.gameRenderer.gameRenderState().windowRenderState != null) {
            WindowRenderState ws = mc.gameRenderer.gameRenderState().windowRenderState;
            winW = ws.width;
            winH = ws.height;
            guiScale = ws.guiScale;
        }
        return evaluateComposite(state, screenOrOverlayActive, winW, winH, guiScale).state();
    }

    /**
     * Pure testable decision function for replacing a Gnetum composite {@link GuiElementRenderState}.
     */
    public static EvaluationResult evaluateComposite(
            GuiElementRenderState state,
            boolean screenOrOverlayActive,
            int windowWidth,
            int windowHeight,
            int guiScale) {
        if (state == null || state instanceof GnetumSparseCompositeState) {
            return new EvaluationResult(false, state, FallbackReason.NONE, 0, 0, 0, 0.0f);
        }
        BlitKind kind = classifyBlitPipeline(state.pipeline());
        if (kind == BlitKind.NONE) {
            return new EvaluationResult(false, state, FallbackReason.NONE, 0, 0, 0, 0.0f);
        }
        recordBlitKindTelemetry(kind);
        boolean nativeTiledPresent = isNativeTiledBlitterPresent();
        if (kind == BlitKind.FAST_FULLSCREEN || kind == BlitKind.NORMAL_FULLSCREEN) {
            consecutiveNativeQuadDraws = 0;
            if (nativeTiledPresent && !fullscreenFallbackObserved) {
                fullscreenFallbackObserved = true;
            }
        } else if (nativeTiledPresent) {
            consecutiveNativeQuadDraws++;
            if (fullscreenFallbackObserved && consecutiveNativeQuadDraws >= NATIVE_TILED_QUIET_DRAWS) {
                fullscreenFallbackObserved = false;
            }
            // Gnetum's own TiledRenderState is already emitting per-tile QUAD_FAST_BLIT/QUAD_BLIT
            // quads; always pass it through untouched rather than double-tiling it, while keeping
            // vertex tracking armed only until NATIVE_TILED_QUIET_DRAWS consecutive quad draws.
            nativeTiledPassthroughs++;
            lastMergedQuads = 0;
            lastFallbackReason = FallbackReason.NATIVE_TILED_ACTIVE;
            maybeLogBenchTelemetry();
            return new EvaluationResult(false, state, FallbackReason.NATIVE_TILED_ACTIVE, 0, 0, 0, 0.0f);
        }
        if (!GnetumSparseConfig.isActive()) {
            return recordFallback(state, FallbackReason.DISABLED, 0, 0, 0.0f);
        }

        TextureSetup texSetup = state.textureSetup();
        GpuTextureView view = (texSetup != null) ? texSetup.texure0() : null;
        GpuTexture tex = (view != null) ? view.texture() : null;
        if (tex == null || tex.isClosed()) {
            return recordFallback(state, FallbackReason.MISSING_TEXTURE, 0, 0, 0.0f);
        }

        TextureSlot slot = findOrRegisterSlot(tex);
        slot.lastTouchedSeq = ++touchSeq;

        if (screenOrOverlayActive) {
            return recordFallback(state, FallbackReason.SCREEN_OR_OVERLAY_ACTIVE,
                    slot.grid.occupiedTileCount(), slot.grid.totalTileCount(), slot.grid.tileOccupancyRatio());
        }
        if (!slot.tracked) {
            return recordFallback(state, FallbackReason.UNTRACKED, 0, 0, 0.0f);
        }
        if (slot.fallbackFullScreen) {
            return recordFallback(state, FallbackReason.FALLBACK_FLAGGED,
                    slot.grid.occupiedTileCount(), slot.grid.totalTileCount(), slot.grid.tileOccupancyRatio());
        }

        int texW = tex.getWidth(0);
        int texH = tex.getHeight(0);
        if (texW <= 0 || texH <= 0
                || texW != slot.grid.fbWidth() || texH != slot.grid.fbHeight()
                || windowWidth <= 0 || windowHeight <= 0 || guiScale <= 0) {
            return recordFallback(state, FallbackReason.DIMENSION_MISMATCH,
                    slot.grid.occupiedTileCount(), slot.grid.totalTileCount(), slot.grid.tileOccupancyRatio());
        }
        boolean fullResMatch = (texW == windowWidth && texH == windowHeight);
        boolean integerDownscaleMatch = (windowWidth == texW * guiScale && windowHeight == texH * guiScale);
        if (!fullResMatch && !integerDownscaleMatch) {
            return recordFallback(state, FallbackReason.DIMENSION_MISMATCH,
                    slot.grid.occupiedTileCount(), slot.grid.totalTileCount(), slot.grid.tileOccupancyRatio());
        }

        if (slot.grid.isEmpty()) {
            return recordFallback(state, FallbackReason.EMPTY_GRID, 0, slot.grid.totalTileCount(), 0.0f);
        }
        if (slot.grid.exceedsFallbackThreshold(GnetumTileGrid.DEFAULT_MAX_OCCUPANCY_RATIO)) {
            return recordFallback(state, FallbackReason.EXCEEDS_COVERAGE_CUTOFF,
                    slot.grid.occupiedTileCount(), slot.grid.totalTileCount(), slot.grid.mergedPixelCoverageRatio());
        }

        RenderPipeline quadPipeline = resolveQuadPipeline(kind, state.pipeline());
        if (quadPipeline == null) {
            return recordFallback(state, FallbackReason.PIPELINE_UNAVAILABLE,
                    slot.grid.occupiedTileCount(), slot.grid.totalTileCount(), slot.grid.mergedPixelCoverageRatio());
        }

        GnetumTileGrid.PixelRect[] rects = slot.grid.getMergedRects();
        if (rects.length == 0) {
            return recordFallback(state, FallbackReason.EMPTY_GRID, 0, slot.grid.totalTileCount(), 0.0f);
        }

        float orthoW = (float) windowWidth / (float) guiScale;
        float orthoH = (float) windowHeight / (float) guiScale;
        GnetumSparseCompositeState replacement = new GnetumSparseCompositeState(
                quadPipeline,
                texSetup,
                state.scissorArea(),
                state.bounds(),
                rects,
                texW,
                texH,
                orthoW,
                orthoH);

        int occ = slot.grid.occupiedTileCount();
        int tot = slot.grid.totalTileCount();
        float cov = slot.grid.mergedPixelCoverageRatio();
        sparseReplacements++;
        lastOccupiedTiles = occ;
        lastTotalTiles = tot;
        lastMergedQuads = rects.length;
        lastCoverageRatio = cov;
        lastFallbackReason = FallbackReason.NONE;
        maybeLogBenchTelemetry();
        return new EvaluationResult(true, replacement, FallbackReason.NONE, occ, tot, rects.length, cov);
    }

    private static EvaluationResult recordFallback(
            GuiElementRenderState state,
            FallbackReason reason,
            int occupied,
            int total,
            float coverage) {
        fullScreenFallbacks++;
        lastOccupiedTiles = occupied;
        lastTotalTiles = total;
        lastMergedQuads = 0;
        lastCoverageRatio = coverage;
        lastFallbackReason = reason;
        maybeLogBenchTelemetry();
        return new EvaluationResult(false, state, reason, occupied, total, 0, coverage);
    }

    private static void recordBlitKindTelemetry(BlitKind kind) {
        switch (kind) {
            case FAST_FULLSCREEN -> fastBlitCount++;
            case NORMAL_FULLSCREEN -> blitCount++;
            case FAST_QUAD -> quadFastBlitCount++;
            case NORMAL_QUAD -> quadBlitCount++;
            case NONE -> {}
        }
    }

    private static void maybeLogBenchTelemetry() {
        if (!BenchTelemetry.ENABLED) {
            return;
        }
        long total = fastBlitCount + blitCount + quadFastBlitCount + quadBlitCount;
        if (total - benchTelemetryLastLogTotal >= BenchTelemetry.LOG_INTERVAL_FRAMES) {
            benchTelemetryLastLogTotal = total;
            LOGGER.info("[borealium-renderopt] {}", formatBenchTelemetrySummary());
        }
    }

    /**
     * Formats exact Gnetum composite pipeline counts for {@code -Dborealium.benchTelemetry=true}.
     */
    public static String formatBenchTelemetrySummary() {
        return String.format(
                Locale.ROOT,
                "Gnetum composite telemetry: fastBlit=%d, blit=%d, quadFastBlit=%d, quadBlit=%d, "
                        + "sparseReplaced=%d, nativeTiledPassthrough=%d, fallbacks=%d, "
                        + "lastFallback=%s, doubleWrapAvoided=%s",
                fastBlitCount,
                blitCount,
                quadFastBlitCount,
                quadBlitCount,
                sparseReplacements,
                nativeTiledPassthroughs,
                fullScreenFallbacks,
                lastFallbackReason.name(),
                shouldSkipVertexWrapping());
    }

    private static RenderPipeline resolveQuadPipeline(BlitKind kind, RenderPipeline current) {
        if (kind == BlitKind.FAST_QUAD) {
            return current;
        }
        if (kind == BlitKind.NORMAL_QUAD) {
            return current;
        }
        if (kind == BlitKind.FAST_FULLSCREEN) {
            if (testQuadFastBlit != null) {
                return testQuadFastBlit;
            }
            if (cachedQuadFastBlit != null) {
                return cachedQuadFastBlit;
            }
            resolveViaReflectionOnce();
            return cachedQuadFastBlit;
        }
        if (kind == BlitKind.NORMAL_FULLSCREEN) {
            if (testQuadBlit != null) {
                return testQuadBlit;
            }
            if (cachedQuadBlit != null) {
                return cachedQuadBlit;
            }
            resolveViaReflectionOnce();
            return cachedQuadBlit;
        }
        return null;
    }

    private static void resolveViaReflectionOnce() {
        if (reflectionAttempted) {
            return;
        }
        reflectionAttempted = true;
        try {
            Class<?> blitterClass = Class.forName(GNETUM_BLITTER_CLASS);
            Field fastField = blitterClass.getField("QUAD_FAST_BLIT");
            Object fastVal = fastField.get(null);
            if (fastVal instanceof RenderPipeline rp) {
                cachedQuadFastBlit = rp;
            }
            Field normalField = blitterClass.getField("QUAD_BLIT");
            Object normalVal = normalField.get(null);
            if (normalVal instanceof RenderPipeline rp) {
                cachedQuadBlit = rp;
            }
        } catch (Throwable ignored) {
            // Gnetum absent or incompatible version — stay null and fall back cleanly.
        }
    }

    private static boolean isTransparentBlack(Vector4fc color) {
        return color != null
                && color.x() == 0.0f
                && color.y() == 0.0f
                && color.z() == 0.0f
                && color.w() == 0.0f;
    }

    private static TextureSlot findOrRegisterIfGnetum(GpuTexture tex) {
        TextureSlot existing = findExistingSlot(tex);
        if (existing != null) {
            return existing;
        }
        if (isGnetumFboLabel(tex.getLabel())) {
            return allocateSlot(tex);
        }
        return null;
    }

    private static TextureSlot findOrRegisterSlot(GpuTexture tex) {
        TextureSlot existing = findExistingSlot(tex);
        if (existing != null) {
            return existing;
        }
        return allocateSlot(tex);
    }

    private static TextureSlot findExistingSlot(GpuTexture tex) {
        for (int i = 0; i < MAX_SLOTS; i++) {
            TextureSlot slot = SLOTS[i];
            if (slot.texture == tex) {
                return slot;
            }
            if (slot.texture != null && slot.texture.isClosed()) {
                slot.clearSlot();
            }
        }
        return null;
    }

    private static TextureSlot allocateSlot(GpuTexture tex) {
        TextureSlot lru = null;
        for (int i = 0; i < MAX_SLOTS; i++) {
            TextureSlot slot = SLOTS[i];
            if (slot.texture == null || slot.texture.isClosed()) {
                slot.resetForTexture(tex, ++touchSeq);
                return slot;
            }
            if (lru == null || slot.lastTouchedSeq < lru.lastTouchedSeq) {
                lru = slot;
            }
        }
        lru.resetForTexture(tex, ++touchSeq);
        return lru;
    }

    /**
     * Compact status string for {@code /borealium status}.
     */
    public static String statusText() {
        if (!GnetumSparseConfig.isActive()) {
            return "gnetumSparse=off";
        }
        return String.format(
                Locale.ROOT,
                "gnetumSparse=ON (repl=%d fb=%d cov=%.1f%% q=%d)",
                sparseReplacements,
                fullScreenFallbacks,
                lastCoverageRatio * 100.0f,
                lastMergedQuads);
    }

    public static long sparseReplacements() {
        return sparseReplacements;
    }

    public static long fullScreenFallbacks() {
        return fullScreenFallbacks;
    }

    public static long fastBlitCount() {
        return fastBlitCount;
    }

    public static long blitCount() {
        return blitCount;
    }

    public static long quadFastBlitCount() {
        return quadFastBlitCount;
    }

    public static long quadBlitCount() {
        return quadBlitCount;
    }

    public static long nativeTiledPassthroughs() {
        return nativeTiledPassthroughs;
    }

    public static int lastOccupiedTiles() {
        return lastOccupiedTiles;
    }

    public static int lastTotalTiles() {
        return lastTotalTiles;
    }

    public static int lastMergedQuads() {
        return lastMergedQuads;
    }

    public static float lastCoverageRatio() {
        return lastCoverageRatio;
    }

    public static FallbackReason lastFallbackReason() {
        return lastFallbackReason;
    }

    /**
     * Returns the tracked grid for {@code tex} (test inspection helper).
     */
    public static GnetumTileGrid getTrackedGridForTesting(GpuTexture tex) {
        TextureSlot slot = findExistingSlot(tex);
        return slot != null ? slot.grid : null;
    }

    public static boolean isTextureFallbackForTesting(GpuTexture tex) {
        TextureSlot slot = findExistingSlot(tex);
        return slot == null || !slot.tracked || slot.fallbackFullScreen;
    }

    public static void setQuadPipelinesForTesting(RenderPipeline quadFastBlit, RenderPipeline quadBlit) {
        testQuadFastBlit = quadFastBlit;
        testQuadBlit = quadBlit;
    }

    public static void setNativeTiledBlitterPresentForTesting(Boolean override) {
        nativeTiledBlitterOverrideForTesting = override;
    }

    public static void resetForTesting() {
        for (int i = 0; i < MAX_SLOTS; i++) {
            SLOTS[i].clearSlot();
        }
        touchSeq = 0L;
        activeGuiTrackSlot = null;
        activeTrackScaleX = 0.0f;
        activeTrackScaleY = 0.0f;
        elementTrackingArmed = false;
        activeGuiExecuteDrawRangeTex = null;
        reflectionAttempted = false;
        cachedQuadFastBlit = null;
        cachedQuadBlit = null;
        testQuadFastBlit = null;
        testQuadBlit = null;
        nativeTiledBlitterDetected = null;
        nativeTiledBlitterOverrideForTesting = null;
        fullscreenFallbackObserved = false;
        consecutiveNativeQuadDraws = 0;
        fastBlitCount = 0L;
        blitCount = 0L;
        quadFastBlitCount = 0L;
        quadBlitCount = 0L;
        nativeTiledPassthroughs = 0L;
        sparseReplacements = 0L;
        fullScreenFallbacks = 0L;
        lastOccupiedTiles = 0;
        lastTotalTiles = 0;
        lastMergedQuads = 0;
        lastCoverageRatio = 0.0f;
        lastFallbackReason = FallbackReason.NONE;
        benchTelemetryLastLogTotal = 0L;
        GnetumSparseConfig.setEnabledOverrideForTesting(null);
        GnetumSparseConfig.setMasterActiveOverrideForTesting(null);
    }
}
