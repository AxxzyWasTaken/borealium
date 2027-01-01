package org.aurora.borealium.hudtext;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.SharedConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.font.TextRenderable;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.state.WindowRenderState;
import net.minecraft.client.renderer.state.gui.BlitRenderState;
import net.minecraft.client.renderer.state.gui.GlyphRenderState;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import net.minecraft.client.renderer.state.gui.GuiRenderState;
import org.aurora.borealium.BorealiumMod;
import org.joml.Matrix3x2fc;
import org.joml.Vector4f;
import org.joml.Vector4fc;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Event-driven, dirty-invalidated {@code 16×16} tiled offscreen HUD compositor.
 *
 * <p>Decouples static/periodic HUD rendering from uncapped 3D world rendering (default 120 Hz
 * phase-preserving refresh or immediate 0-frame redraw on any HUD state change) while keeping
 * scene-dependent blends ({@code CROSSHAIR} {@code INVERT}, {@code VIGNETTE}, {@code NAUSEA})
 * rendered live against the 3D swapchain every frame.</p>
 *
 * <p>Automatically adapts via smoothed frame-time hysteresis so capped or GPU-bound sessions
 * ({@code <= ~160 FPS} at 120 Hz) run zero-cost vanilla direct rendering without paying offscreen
 * clear/store/composite bandwidth, verifies runtime mixin hook handshakes before ever skipping
 * HUD extraction, stands down automatically when {@code gnetum} or {@code exordium} is installed,
 * and disposes all GPU resources cleanly on resize, toggle-off, and shutdown with zero VRAM leaks.</p>
 */
public final class OffscreenHudCompositor {
    public enum FrameMode {
        /** Normal vanilla direct-to-swapchain rendering (screens, overlays, disabled, unsupported). */
        BYPASS,
        /** Reuse cached offscreen HUD texture: extract only cameraOverlays+crosshair and blit merged tiles. */
        COMPOSITE_CACHED,
        /** Full HUD redraw: split live base vs cached strata, render cached strata offscreen, merge 16×16 tiles. */
        REDRAW_OFFSCREEN
    }

    public static final Vector4fc TRANSPARENT_CLEAR = new Vector4f(0.0f, 0.0f, 0.0f, 0.0f);

    /**
     * Hysteresis thresholds relative to {@code refreshIntervalNs}:
     * engage caching once smoothed frame time {@code <= 60%} of refresh interval (e.g. {@code >= 200 FPS}
     * at 120 Hz) and disengage back to direct rendering if it slows past {@code 75%} ({@code <= 160 FPS}).
     */
    public static final double ENGAGE_FRAME_RATIO = 0.60;
    public static final double DISENGAGE_FRAME_RATIO = 0.75;
    /** Sliding window size for reuse-ratio evaluation; enters cooldown if reuse < 25%. */
    public static final int REUSE_WINDOW_FRAMES = 16;
    public static final int REUSE_MIN_CACHED_FRAMES = 4;
    public static final int LOW_REUSE_COOLDOWN_FRAMES = 60;
    private static final long MIN_SAMPLE_FRAME_NS = 100_000L;     // 0.1 ms
    private static final long MAX_SAMPLE_FRAME_NS = 250_000_000L; // 250 ms

    private static final Supplier<String> OFFSCREEN_PASS_LABEL = () -> "Borealium Offscreen HUD";
    private static final Supplier<String> COMPOSITE_PASS_LABEL = () -> "Borealium HUD Tile Composite";
    private static final Supplier<String> COMPOSITE_VBO_LABEL = () -> "Borealium HUD Tile Composite VBO";
    private static final int COMPOSITE_VBO_INITIAL_BYTES = 16384;

    private static final OffscreenHudCompositor INSTANCE = new OffscreenHudCompositor(System::nanoTime);

    private final LongSupplier clockNs;
    private final AtomicLong explicitInvalidationEpoch = new AtomicLong(1L);
    private final HudStateSnapshot lastCommittedSnapshot = new HudStateSnapshot();
    private final HudStateSnapshot currentSnapshot = new HudStateSnapshot();
    private final DirtyTileGrid dirtyTileGrid = new DirtyTileGrid();
    private final List<DirtyTileGrid.PixelRect> cachedTiles = new ArrayList<>(16);

    // Render-thread owned GPU resources (disposed on resize/disable/shutdown)
    private TextureTarget offscreenTarget;
    private boolean offscreenTargetHasDepth;
    private StagedVertexBuffer compositeVertexBuffer;

    // Runtime mixin handshake verification (prevents flicker/blank HUD if any optional hook failed)
    private boolean renderHookSeen;
    private boolean splitWrapperConfirmed;
    private boolean clearFusionConfirmed;
    private boolean handshakeFailed;

    // Adaptive FPS gating & low-reuse cooldown (prevents paying offscreen cost when HUD mutates every frame)
    private long lastObservedFrameNs;
    private long emaFrameNs;
    private boolean paceEngaged;
    private int reuseWindowFrames;
    private int reuseWindowHits;
    private int lowReuseCooldownFrames;

    // Frame-scoped state (render thread only)
    private FrameMode activeFrameMode = FrameMode.BYPASS;
    private boolean activeRedrawWasTimed;
    private int hudSplitStratum = -1;
    private int hudSplitDrawIndex;
    private boolean inCachedRegion;
    private boolean offscreenAborted;
    private boolean offscreenNeedsDepth;
    private int activeFbWidth;
    private int activeFbHeight;
    private int activeGuiScale;
    private long activeFrameNowNs;

    // Cache validity state
    private boolean hasValidCache;
    private int cachedFbWidth;
    private int cachedFbHeight;
    private int cachedGuiScale;
    private long lastRedrawNs;

    // Telemetry
    private long framesBypassed;
    private long framesBypassedLowFps;
    private long framesBypassedLowReuse;
    private long framesReused;
    private long framesRedrawn;
    private long framesAbortedUnsafePipeline;

    public OffscreenHudCompositor(LongSupplier clockNs) {
        this.clockNs = clockNs != null ? clockNs : System::nanoTime;
    }

    public static OffscreenHudCompositor getInstance() {
        return INSTANCE;
    }

    /**
     * Marks the offscreen HUD cache dirty so the very next eligible frame performs a 0-latency
     * redraw. Safe to call from any thread.
     */
    public void invalidate(String reason) {
        explicitInvalidationEpoch.incrementAndGet();
    }

    /**
     * Called from {@code GameRenderer.resize(int, int)} on the render thread.
     * Immediately invalidates the cache and releases old-size GPU buffers so resized windows
     * never hold stale VRAM.
     */
    public void onResize(int newWidth, int newHeight) {
        explicitInvalidationEpoch.incrementAndGet();
        hasValidCache = false;
        cachedTiles.clear();
        if (offscreenTarget != null
                && (offscreenTarget.width != newWidth || offscreenTarget.height != newHeight
                || newWidth <= 0 || newHeight <= 0)) {
            destroyOffscreenTarget();
        }
    }

    /**
     * Disposes all GPU resources (offscreen {@link TextureTarget} color/depth textures and views
     * plus the dedicated tile composite {@link StagedVertexBuffer}). Safe to call repeatedly.
     */
    public void disposeGpuResources() {
        hasValidCache = false;
        cachedTiles.clear();
        activeFrameMode = FrameMode.BYPASS;
        destroyOffscreenTarget();
        if (compositeVertexBuffer != null) {
            try {
                compositeVertexBuffer.close();
            } finally {
                compositeVertexBuffer = null;
            }
        }
    }

    private void destroyOffscreenTarget() {
        if (offscreenTarget != null) {
            try {
                offscreenTarget.destroyBuffers();
            } finally {
                offscreenTarget = null;
                offscreenTargetHasDepth = false;
            }
        }
    }

    // --- Runtime mixin handshake hooks ---

    public void markRenderHookSeen() {
        this.renderHookSeen = true;
    }

    public void markSplitWrapperConfirmed() {
        this.splitWrapperConfirmed = true;
    }

    public void markClearFusionConfirmed() {
        this.clearFusionConfirmed = true;
    }

    public boolean isClearFusionConfirmed() {
        return this.clearFusionConfirmed;
    }

    public boolean isHandshakeFailed() {
        return this.handshakeFailed;
    }

    /**
     * Permanently latches the compositor into vanilla {@code BYPASS} mode when a required mixin
     * hook failed to apply, preventing HUD flicker, smearing, or disappearing elements.
     */
    public void latchHandshakeFailure(String missingHook) {
        if (!this.handshakeFailed) {
            this.handshakeFailed = true;
            BorealiumMod.LOGGER.warn(
                    "Borealium offscreen HUD compositor standing down to vanilla rendering: required hook '{}' did not fire",
                    missingHook);
        }
        abortRedraw();
        disposeGpuResources();
    }

    /**
     * Returns {@code true} iff all required mixin hooks have been verified at runtime for safe
     * cached-frame reuse.
     */
    public boolean isHandshakeReadyForReuse() {
        if (handshakeFailed || !renderHookSeen || !splitWrapperConfirmed) {
            return false;
        }
        return cachedTiles.isEmpty() || clearFusionConfirmed;
    }

    /**
     * Pure pipeline safety check: returns {@code true} iff rendering with {@code pipeline} into a
     * {@code (0, 0, 0, 0)}-cleared RGBA8 offscreen target and compositing with
     * {@code GUI_TEXTURED_PREMULTIPLIED_ALPHA} produces mathematically identical results to direct
     * swapchain rendering.
     *
     * <p>Accepts {@code BlendFunction.TRANSLUCENT} and {@code TRANSLUCENT_PREMULTIPLIED_ALPHA},
     * plus explicitly whitelisted opaque pipelines known to emit {@code alpha == 1.0}
     * ({@code RenderPipelines.GUI_OPAQUE_TEXTURED_BACKGROUND}). Rejects scene-dependent blends
     * ({@code CROSSHAIR}/{@code INVERT}, {@code ADDITIVE}, {@code VIGNETTE}), unknown blend-less
     * pipelines that might write {@code alpha < 1.0}, multi-target pipelines, and partial write masks.</p>
     */
    public static boolean isOffscreenSafePipeline(RenderPipeline pipeline) {
        if (pipeline == null) {
            return false;
        }
        List<ColorTargetState> targets = pipeline.getColorTargetStates();
        if (targets == null || targets.size() != 1) {
            return false;
        }
        ColorTargetState target = targets.get(0);
        if (target == null || target.writeMask() != ColorTargetState.WRITE_ALL) {
            return false;
        }
        Optional<BlendFunction> blendOpt = target.blendFunction();
        if (blendOpt.isEmpty()) {
            // Only whitelist known alpha=1.0 opaque GUI pipelines; unknown blend-less pipelines
            // can write alpha < 1.0 which would leak background scene during premultiplied composite.
            return pipeline == RenderPipelines.GUI_OPAQUE_TEXTURED_BACKGROUND;
        }
        BlendFunction blend = blendOpt.get();
        return BlendFunction.TRANSLUCENT.equals(blend)
                || BlendFunction.TRANSLUCENT_PREMULTIPLIED_ALPHA.equals(blend);
    }

    /**
     * Pure hysteresis helper deciding whether world FPS is fast enough to amortize offscreen HUD
     * redraws over multiple frames.
     */
    public static boolean updatePaceGate(boolean currentlyEngaged, long emaFrameNs, long refreshIntervalNs) {
        if (emaFrameNs <= 0L || refreshIntervalNs <= 0L) {
            return false;
        }
        long engageThreshold = (long) (refreshIntervalNs * ENGAGE_FRAME_RATIO);
        long disengageThreshold = (long) (refreshIntervalNs * DISENGAGE_FRAME_RATIO);
        if (currentlyEngaged) {
            return emaFrameNs < disengageThreshold;
        }
        return emaFrameNs <= engageThreshold;
    }

    /**
     * Pure helper deciding whether a completed reuse evaluation window had too few cached frames
     * (e.g. continuous camera rotation with F3/locator bar active, or unsafe-pipeline aborts)
     * and should enter a temporary zero-cost vanilla {@code BYPASS} cooldown.
     */
    public static boolean shouldEnterLowReuseCooldown(int windowFrames, int windowReused) {
        return windowFrames >= REUSE_WINDOW_FRAMES && windowReused < REUSE_MIN_CACHED_FRAMES;
    }

    /**
     * Pure phase-preserving redraw timestamp advancement so timed redraws maintain true target Hz
     * instead of aliasing to {@code fps / ceil(fps / targetHz)}.
     */
    public static long advanceRedrawTimestamp(
            long prevRedrawNs,
            long nowNs,
            long refreshIntervalNs,
            boolean wasTimedRedraw
    ) {
        if (!wasTimedRedraw || prevRedrawNs <= 0L || refreshIntervalNs <= 0L) {
            return nowNs;
        }
        long stepped = prevRedrawNs + refreshIntervalNs;
        long floor = nowNs - refreshIntervalNs;
        long next = Math.max(stepped, floor);
        return Math.min(next, nowNs);
    }

    /**
     * Pure state-machine decision helper (100% unit-testable without Minecraft/Vulkan bootstrap).
     */
    public static FrameMode decideFrameMode(
            boolean enabled,
            boolean eligibleContext,
            boolean paceAllowed,
            boolean handshakeReady,
            boolean hasValidCache,
            boolean stateChanged,
            long nowNs,
            long lastRedrawNs,
            long refreshIntervalNs
    ) {
        if (!enabled || !eligibleContext || !paceAllowed) {
            return FrameMode.BYPASS;
        }
        if (!hasValidCache || stateChanged || !handshakeReady) {
            return FrameMode.REDRAW_OFFSCREEN;
        }
        if ((nowNs - lastRedrawNs) >= refreshIntervalNs) {
            return FrameMode.REDRAW_OFFSCREEN;
        }
        return FrameMode.COMPOSITE_CACHED;
    }

    /**
     * Begins a frame at {@code Gui.extractRenderState(DeltaTracker, boolean, boolean)}.
     */
    public FrameMode beginGuiExtract(Minecraft mc, boolean renderLevel, boolean isGameLoadFinished) {
        resetPerFrameTracking();

        boolean enabled = HudTextConfig.isHudCompositorEnabled() && !handshakeFailed;
        if (!enabled) {
            if (offscreenTarget != null || compositeVertexBuffer != null) {
                disposeGpuResources();
            }
            hasValidCache = false;
            framesBypassed++;
            activeFrameMode = FrameMode.BYPASS;
            return FrameMode.BYPASS;
        }

        if (mc == null || mc.gui == null || mc.gui.hud == null || mc.getWindow() == null) {
            hasValidCache = false;
            framesBypassed++;
            activeFrameMode = FrameMode.BYPASS;
            return FrameMode.BYPASS;
        }

        // Use the exact same WindowRenderState dimensions as GuiRenderer when available to prevent
        // 1-frame size mismatches across resize boundaries.
        WindowRenderState winState = (mc.gameRenderer != null && mc.gameRenderer.gameRenderState() != null)
                ? mc.gameRenderer.gameRenderState().windowRenderState
                : null;
        boolean minimized = winState != null && winState.isMinimized;
        int fbWidth = (winState != null && winState.width > 0) ? winState.width : mc.getWindow().getWidth();
        int fbHeight = (winState != null && winState.height > 0) ? winState.height : mc.getWindow().getHeight();
        int guiScale = (winState != null && winState.guiScale > 0) ? winState.guiScale : mc.getWindow().getGuiScale();

        long nowNs = clockNs.getAsLong();
        long refreshIntervalNs = HudTextConfig.hudRefreshIntervalNs();
        updateFrameTimeEma(nowNs, refreshIntervalNs);

        boolean eligible = renderLevel
                && isGameLoadFinished
                && !minimized
                && mc.gui.screen() == null
                && mc.gui.overlay() == null
                && !SharedConstants.DEBUG_ACTIVE_TEXT_AREAS
                && !SharedConstants.DEBUG_CURSOR_POS
                && fbWidth > 0
                && fbHeight > 0
                && guiScale > 0;

        if (!eligible) {
            // Invalidate when any screen/overlay opens so closing it triggers an instant fresh HUD redraw.
            hasValidCache = false;
            framesBypassed++;
            activeFrameMode = FrameMode.BYPASS;
            return FrameMode.BYPASS;
        }

        boolean paceAllowed = !HudTextConfig.isHudAdaptiveFpsGateEnabled() || paceEngaged;
        if (!paceAllowed) {
            hasValidCache = false;
            framesBypassed++;
            framesBypassedLowFps++;
            activeFrameMode = FrameMode.BYPASS;
            return FrameMode.BYPASS;
        }

        if (lowReuseCooldownFrames > 0) {
            lowReuseCooldownFrames--;
            hasValidCache = false;
            framesBypassed++;
            framesBypassedLowReuse++;
            activeFrameMode = FrameMode.BYPASS;
            return FrameMode.BYPASS;
        }

        this.activeFbWidth = fbWidth;
        this.activeFbHeight = fbHeight;
        this.activeGuiScale = guiScale;
        this.activeFrameNowNs = nowNs;

        currentSnapshot.captureFrom(mc, fbWidth, fbHeight, guiScale, explicitInvalidationEpoch.get());
        boolean cacheAlive = isCacheAliveFor(fbWidth, fbHeight, guiScale);
        boolean stateChanged = !cacheAlive || !currentSnapshot.matches(lastCommittedSnapshot);
        boolean handshakeReady = isHandshakeReadyForReuse();

        FrameMode mode = decideFrameMode(
                true,
                true,
                true,
                handshakeReady,
                cacheAlive,
                stateChanged,
                nowNs,
                lastRedrawNs,
                refreshIntervalNs);

        this.activeFrameMode = mode;
        this.activeRedrawWasTimed = (mode == FrameMode.REDRAW_OFFSCREEN)
                && cacheAlive
                && !stateChanged
                && handshakeReady;

        if (mode == FrameMode.COMPOSITE_CACHED) {
            framesReused++;
            recordReuseOutcome(true);
        } else if (mode == FrameMode.REDRAW_OFFSCREEN) {
            framesRedrawn++;
            recordReuseOutcome(false);
        } else {
            framesBypassed++;
        }
        return mode;
    }

    void recordReuseOutcome(boolean reused) {
        if (!HudTextConfig.isHudAdaptiveFpsGateEnabled()) {
            return;
        }
        reuseWindowFrames++;
        if (reused) {
            reuseWindowHits++;
        }
        if (reuseWindowFrames >= REUSE_WINDOW_FRAMES) {
            if (shouldEnterLowReuseCooldown(reuseWindowFrames, reuseWindowHits)) {
                lowReuseCooldownFrames = LOW_REUSE_COOLDOWN_FRAMES;
            }
            reuseWindowFrames = 0;
            reuseWindowHits = 0;
        }
    }

    int lowReuseCooldownFrames() {
        return lowReuseCooldownFrames;
    }

    private void updateFrameTimeEma(long nowNs, long refreshIntervalNs) {
        if (lastObservedFrameNs != 0L) {
            long dt = nowNs - lastObservedFrameNs;
            if (dt >= MIN_SAMPLE_FRAME_NS && dt <= MAX_SAMPLE_FRAME_NS) {
                if (emaFrameNs == 0L) {
                    emaFrameNs = dt;
                } else {
                    // EMA alpha = 0.25 (3/4 old + 1/4 new)
                    emaFrameNs = (emaFrameNs * 3L + dt) >>> 2;
                }
                paceEngaged = updatePaceGate(paceEngaged, emaFrameNs, refreshIntervalNs);
            }
        }
        lastObservedFrameNs = nowNs;
    }

    /**
     * Records the stratum boundary immediately after {@code Hud.extractCrosshair} during a
     * {@link FrameMode#REDRAW_OFFSCREEN} frame.
     */
    public void markHudSplitStratum(int stratumIndex) {
        if (activeFrameMode == FrameMode.REDRAW_OFFSCREEN && hudSplitStratum < 0) {
            hudSplitStratum = Math.max(0, stratumIndex);
        }
    }

    public int hudSplitStratumRaw() {
        return hudSplitStratum;
    }

    public int hudSplitStratumOrDefault() {
        return hudSplitStratum >= 0 ? hudSplitStratum : 0;
    }

    public FrameMode activeFrameMode() {
        return activeFrameMode;
    }

    public boolean isCacheAliveFor(int fbWidth, int fbHeight, int guiScale) {
        if (!hasValidCache || cachedFbWidth != fbWidth || cachedFbHeight != fbHeight || cachedGuiScale != guiScale) {
            return false;
        }
        if (cachedTiles.isEmpty()) {
            return true;
        }
        if (offscreenTarget == null || offscreenTarget.width != fbWidth || offscreenTarget.height != fbHeight) {
            return false;
        }
        GpuTexture colorTex = offscreenTarget.getColorTexture();
        GpuTextureView colorView = offscreenTarget.getColorTextureView();
        return colorTex != null && !colorTex.isClosed() && colorView != null && !colorView.isClosed();
    }

    /**
     * Called at {@code GuiRenderer.render()} HEAD on {@link FrameMode#COMPOSITE_CACHED} frames:
     * appends our cached minimal merged {@code 16×16} tile blits onto a fresh stratum so
     * {@code GuiRenderer} draws them in ONE single batched draw right after the live crosshair.
     */
    public void appendCachedTileBlitsIfReady(GuiRenderState renderState, int fbWidth, int fbHeight, int guiScale) {
        if (activeFrameMode != FrameMode.COMPOSITE_CACHED || renderState == null) {
            return;
        }
        if (!isCacheAliveFor(fbWidth, fbHeight, guiScale)) {
            hasValidCache = false;
            return;
        }
        if (cachedTiles.isEmpty()) {
            return;
        }
        GpuTextureView colorView = offscreenTarget.getColorTextureView();
        GpuSampler sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        TextureSetup setup = TextureSetup.singleTexture(colorView, sampler);

        renderState.nextStratum();
        for (int i = 0; i < cachedTiles.size(); i++) {
            renderState.addGuiElement(new HudTileBlitRenderState(
                    setup, cachedTiles.get(i), fbWidth, fbHeight, guiScale));
        }
    }

    // --- Split mesh-building callbacks during REDRAW_OFFSCREEN ---

    public void beginRedrawMeshBuild(int fbWidth, int fbHeight, int guiScale) {
        this.activeFbWidth = fbWidth;
        this.activeFbHeight = fbHeight;
        this.activeGuiScale = guiScale;
        this.inCachedRegion = false;
        this.hudSplitDrawIndex = 0;
        this.offscreenAborted = false;
        this.offscreenNeedsDepth = false;
        this.dirtyTileGrid.reset(fbWidth, fbHeight);
    }

    public void onEnterCachedRegion(int currentDrawCount) {
        this.inCachedRegion = true;
        this.hudSplitDrawIndex = currentDrawCount;
    }

    /**
     * Observes a single {@link GuiElementRenderState} during redraw mesh building, validating
     * offscreen pipeline safety and recording tight {@code 16×16} dirty tiles.
     *
     * <p>Explicitly computes transformed glyph bounds for {@link GlyphRenderState} (whose vanilla
     * {@code bounds()} returns {@code null}) so HUD text (XP level, stack counts, chat, F3) marks
     * only its tight glyph tiles instead of triggering a full-screen fallback.</p>
     */
    public void observeElement(GuiElementRenderState element) {
        if (!inCachedRegion || offscreenAborted || element == null) {
            return;
        }
        RenderPipeline pipeline = element.pipeline();
        if (!isOffscreenSafePipeline(pipeline)) {
            offscreenAborted = true;
            framesAbortedUnsafePipeline++;
            return;
        }
        if (pipeline.wantsDepthTexture()) {
            offscreenNeedsDepth = true;
        }
        markElementDirtyTiles(element, dirtyTileGrid, activeGuiScale);
    }

    /**
     * Package-visible helper for marking exact dirty tiles of any {@link GuiElementRenderState},
     * including {@link GlyphRenderState} whose {@code bounds()} returns {@code null}.
     */
    static void markElementDirtyTiles(GuiElementRenderState element, DirtyTileGrid grid, int guiScale) {
        if (element instanceof GlyphRenderState glyph) {
            TextRenderable renderable = glyph.renderable();
            Matrix3x2fc pose = glyph.pose();
            if (renderable == null || pose == null) {
                grid.markAll();
                return;
            }
            markTransformedBounds(
                    grid,
                    pose,
                    renderable.left(),
                    renderable.top(),
                    renderable.right(),
                    renderable.bottom(),
                    glyph.scissorArea(),
                    guiScale);
            return;
        }

        ScreenRectangle bounds = element.bounds();
        if (bounds == null && element instanceof BlitRenderState blit) {
            // MC 26.3 GuiRenderer.submitBlitFromItemAtlas (and PiP blits) pass bounds=null!
            Matrix3x2fc pose = blit.pose();
            if (pose == null) {
                grid.markAll();
                return;
            }
            markTransformedBounds(
                    grid,
                    pose,
                    blit.x0(),
                    blit.y0(),
                    blit.x1(),
                    blit.y1(),
                    blit.scissorArea(),
                    guiScale);
            return;
        }

        if (bounds == null) {
            grid.markAll();
            return;
        }
        ScreenRectangle scissor = element.scissorArea();
        ScreenRectangle effective = scissor != null ? bounds.intersection(scissor) : bounds;
        if (effective != null) {
            grid.markGuiRect(
                    effective.left(),
                    effective.top(),
                    effective.right(),
                    effective.bottom(),
                    guiScale);
        }
    }

    private static void markTransformedBounds(
            DirtyTileGrid grid,
            Matrix3x2fc pose,
            float left,
            float top,
            float right,
            float bottom,
            ScreenRectangle scissor,
            int guiScale
    ) {
        if (!Float.isFinite(left) || !Float.isFinite(top)
                || !Float.isFinite(right) || !Float.isFinite(bottom)) {
            grid.markAll();
            return;
        }
        float m00 = pose.m00();
        float m01 = pose.m01();
        float m10 = pose.m10();
        float m11 = pose.m11();
        float m20 = pose.m20();
        float m21 = pose.m21();

        float x0 = m00 * left + m10 * top + m20;
        float y0 = m01 * left + m11 * top + m21;
        float x1 = m00 * right + m10 * top + m20;
        float y1 = m01 * right + m11 * top + m21;
        float x2 = m00 * left + m10 * bottom + m20;
        float y2 = m01 * left + m11 * bottom + m21;
        float x3 = m00 * right + m10 * bottom + m20;
        float y3 = m01 * right + m11 * bottom + m21;

        float minX = Math.min(Math.min(x0, x1), Math.min(x2, x3));
        float minY = Math.min(Math.min(y0, y1), Math.min(y2, y3));
        float maxX = Math.max(Math.max(x0, x1), Math.max(x2, x3));
        float maxY = Math.max(Math.max(y0, y1), Math.max(y2, y3));

        int gx0 = (int) Math.floor(minX);
        int gy0 = (int) Math.floor(minY);
        int gx1 = (int) Math.ceil(maxX);
        int gy1 = (int) Math.ceil(maxY);

        if (scissor != null) {
            gx0 = Math.max(gx0, scissor.left());
            gy0 = Math.max(gy0, scissor.top());
            gx1 = Math.min(gx1, scissor.right());
            gy1 = Math.min(gy1, scissor.bottom());
        }
        if (gx1 > gx0 && gy1 > gy0) {
            grid.markGuiRect(gx0, gy0, gx1, gy1, guiScale);
        }
    }

    public boolean isOffscreenAborted() { return offscreenAborted; }
    public boolean offscreenNeedsDepth() { return offscreenNeedsDepth; }
    public int hudSplitDrawIndex() { return hudSplitDrawIndex; }

    /**
     * Ensures the offscreen {@link TextureTarget} matches {@code (fbWidth, fbHeight, needsDepth)}.
     * Properly disposes previous buffers before allocating new ones. Returns {@code null} if
     * dimensions are invalid or exceed device limits.
     */
    public TextureTarget ensureOffscreenTarget(int fbWidth, int fbHeight, boolean needsDepth) {
        if (fbWidth <= 0 || fbHeight <= 0) {
            destroyOffscreenTarget();
            return null;
        }
        GpuDevice device = RenderSystem.getDevice();
        if (device == null) {
            return null;
        }
        int maxTexSize = device.getDeviceInfo().limits().maxTextureSize();
        if (fbWidth > maxTexSize || fbHeight > maxTexSize) {
            destroyOffscreenTarget();
            return null;
        }

        boolean needsRecreate = offscreenTarget == null
                || offscreenTarget.width != fbWidth
                || offscreenTarget.height != fbHeight
                || (needsDepth && !offscreenTargetHasDepth)
                || offscreenTarget.getColorTexture() == null
                || offscreenTarget.getColorTexture().isClosed()
                || offscreenTarget.getColorTextureView() == null
                || offscreenTarget.getColorTextureView().isClosed()
                || (offscreenTargetHasDepth
                    && (offscreenTarget.getDepthTexture() == null
                        || offscreenTarget.getDepthTexture().isClosed()
                        || offscreenTarget.getDepthTextureView() == null
                        || offscreenTarget.getDepthTextureView().isClosed()));

        if (needsRecreate) {
            destroyOffscreenTarget();
            GpuFormat depthFmt = needsDepth ? GpuFormat.D32_FLOAT : null;
            offscreenTarget = new TextureTarget(
                    "Borealium HUD Offscreen", fbWidth, fbHeight, GpuFormat.RGBA8_UNORM, depthFmt);
            offscreenTargetHasDepth = needsDepth;
        }
        return offscreenTarget;
    }

    /**
     * Builds the merged {@code 16×16} tile list from {@link #dirtyTileGrid} without committing
     * cache validity yet (call {@link #commitRedrawResult()} only after immediate compositing
     * succeeds).
     */
    public void buildRedrawTiles(boolean hasCachedDraws) {
        if (hasCachedDraws) {
            dirtyTileGrid.buildMergedRects(cachedTiles);
        } else {
            cachedTiles.clear();
        }
    }

    /**
     * Commits cache validity after offscreen rendering and immediate compositing both succeeded.
     */
    public void commitRedrawResult() {
        this.cachedFbWidth = activeFbWidth;
        this.cachedFbHeight = activeFbHeight;
        this.cachedGuiScale = activeGuiScale;
        this.lastRedrawNs = advanceRedrawTimestamp(
                this.lastRedrawNs,
                this.activeFrameNowNs,
                HudTextConfig.hudRefreshIntervalNs(),
                this.activeRedrawWasTimed);
        this.lastCommittedSnapshot.copyFrom(currentSnapshot);
        this.hasValidCache = true;
    }

    /**
     * Marks cache invalid (e.g. when a frame aborts offscreen caching due to an unsafe pipeline,
     * blur pass, or failed composite).
     */
    public void abortRedraw() {
        this.hasValidCache = false;
        this.cachedTiles.clear();
    }

    /**
     * Composites the newly merged {@code 16×16} tiles from {@code offscreenTarget} onto
     * {@code mainTarget} at the end of a {@link FrameMode#REDRAW_OFFSCREEN} frame.
     *
     * @return {@code true} if compositing succeeded (or no tiles needed compositing);
     *         {@code false} if textures were closed/missing so caller should abort commit.
     */
    public boolean compositeMergedTilesImmediate(
            RenderTarget mainTarget,
            GpuBufferSlice dynamicTransforms,
            int fbWidth,
            int fbHeight,
            int guiScale
    ) {
        if (cachedTiles.isEmpty()) {
            return true;
        }
        if (offscreenTarget == null || mainTarget == null) {
            return false;
        }
        GpuTextureView srcColorView = offscreenTarget.getColorTextureView();
        GpuTextureView dstColorView = mainTarget.getColorTextureView();
        if (srcColorView == null || srcColorView.isClosed() || dstColorView == null || dstColorView.isClosed()) {
            return false;
        }

        if (compositeVertexBuffer == null) {
            compositeVertexBuffer = new StagedVertexBuffer(COMPOSITE_VBO_LABEL, COMPOSITE_VBO_INITIAL_BYTES);
        }

        RenderPipeline pipeline = RenderPipelines.GUI_TEXTURED_PREMULTIPLIED_ALPHA;
        try {
            StagedVertexBuffer.Draw drawHandle = compositeVertexBuffer.appendDraw(
                    pipeline.getVertexFormatBinding(0), PrimitiveTopology.QUADS);
            VertexConsumer vc = compositeVertexBuffer.getVertexBuilder(drawHandle);

            for (int i = 0; i < cachedTiles.size(); i++) {
                DirtyTileGrid.PixelRect r = cachedTiles.get(i);
                HudTileBlitRenderState.emitQuad(
                        vc,
                        r.guiX0(guiScale),
                        r.guiY0(guiScale),
                        r.guiX1(guiScale),
                        r.guiY1(guiScale),
                        r.u0(fbWidth),
                        r.u1(fbWidth),
                        r.v0(fbHeight),
                        r.v1(fbHeight));
            }

            compositeVertexBuffer.requestIndexCount(drawHandle);
            compositeVertexBuffer.upload();
            RenderSystem.resizeAllAutoStorageIndexBuffers();

            StagedVertexBuffer.ExecuteInfo info = compositeVertexBuffer.getExecuteInfo(drawHandle);
            if (info == null || info.indexCount() <= 0) {
                return false;
            }

            GpuSampler sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
            CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();
            try (RenderPass pass = encoder.createRenderPass(
                    COMPOSITE_PASS_LABEL,
                    dstColorView,
                    Optional.empty(),
                    null,
                    OptionalDouble.empty())) {
                RenderSystem.bindDefaultUniforms(pass);
                pass.setUniform("DynamicTransforms", dynamicTransforms);
                pass.setPipeline(RenderSystem.getCompiledPipeline(pipeline));
                pass.setVertexBuffer(0, info.vertexBuffer().slice());
                pass.disableScissor();
                pass.setUniform("Sampler0", srcColorView, sampler);
                pass.setIndexBuffer(info.indexBuffer(), info.indexType());
                pass.drawIndexed(info.indexCount(), 1, info.firstIndex(), info.baseVertex(), 0);
            }
            return true;
        } finally {
            compositeVertexBuffer.endDraw();
            compositeVertexBuffer.endFrame();
        }
    }

    public static Supplier<String> offscreenPassLabel() {
        return OFFSCREEN_PASS_LABEL;
    }

    public void endGuiRender() {
        resetPerFrameTracking();
    }

    private void resetPerFrameTracking() {
        this.activeFrameMode = FrameMode.BYPASS;
        this.activeRedrawWasTimed = false;
        this.hudSplitStratum = -1;
        this.hudSplitDrawIndex = 0;
        this.inCachedRegion = false;
        this.offscreenAborted = false;
        this.offscreenNeedsDepth = false;
    }

    // --- Read-only inspection / telemetry ---

    public List<DirtyTileGrid.PixelRect> cachedTilesView() {
        return Collections.unmodifiableList(cachedTiles);
    }

    public long framesBypassed() { return framesBypassed; }
    public long framesBypassedLowFps() { return framesBypassedLowFps; }
    public long framesBypassedLowReuse() { return framesBypassedLowReuse; }
    public long framesReused() { return framesReused; }
    public long framesRedrawn() { return framesRedrawn; }
    public long framesAbortedUnsafePipeline() { return framesAbortedUnsafePipeline; }
    public boolean hasValidCache() { return hasValidCache; }
    public long invalidationEpoch() { return explicitInvalidationEpoch.get(); }
}
