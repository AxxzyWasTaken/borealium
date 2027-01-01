package org.aurora.borealium.renderopt;

import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.GpuTexture;
import org.aurora.borealium.vk2.DirectSwapchainPolicy;

import java.util.List;
import java.util.OptionalDouble;

/**
 * Pure RenderPearl-API state machine for Win #5: legacy-VK-1.2-safe Pre-GUI and 3D-HUD
 * depth clear &amp; {@code D32_FLOAT} attachment elision.
 *
 * <p>Requires zero VK 1.3 dynamic-rendering hooks and works identically under both OneClient
 * ({@code Polydium 1.5.3} legacy VK 1.2 {@code VkRenderPass}) and Standalone Fabric VK 1.3.</p>
 *
 * <p>Key improvements:</p>
 * <ul>
 *   <li>Dynamic per-frame screen gate ({@code minecraft.screen == null}) when a blur mod
 *       ({@code blur}/{@code polyblur}) is installed: active gameplay HUD gets full depth-clear
 *       and attachment elision, while pause/inventory blur screens preserve depth cleanly.</li>
 *   <li>Always defers {@code GameRenderer.render3dHud()}'s standalone {@code clearDepthTexture}
 *       (including {@code hasHand == true} gameplay frames) and fuses it as
 *       {@code LOAD_OP_CLEAR} ({@code OptionalDouble.of(0.0)}) into the first matching
 *       {@code createRenderPass} inside {@code render3dHud}/{@code renderItemInHand}, with
 *       automatic flush before unwrapped consumers such as {@code DebugCrosshairRenderer}.</li>
 *   <li>Elides {@code integrate3DHudDepth()} when either nothing drew to 3D HUD depth OR no
 *       active {@code PostChain} in {@code appliedPostEffects} reads
 *       {@code PostChain.MAIN_TARGET_ID}'s depth buffer.</li>
 * </ul>
 */
public final class RenderOptGuiDepthState {
    private static final RenderOptGuiDepthState INSTANCE = new RenderOptGuiDepthState();

    // Dynamic blur-mod screen + fade-out close-grace gate
    private final DirectSwapchainPolicy.ScreenBlurGate blurGate =
            new DirectSwapchainPolicy.ScreenBlurGate();

    // Pre-GUI / post-blur deferred clear state
    private boolean guiDepthClearDeferred;
    private GpuTexture deferredGuiDepthTexture;
    private double deferredGuiClearDepth;
    private boolean guiRangeNeedsDepth;

    // 3D HUD deferred clear state
    private boolean hud3dPhaseActive;
    private boolean hud3dUseSeparateDepth;
    private boolean hud3dDepthClearDeferred;
    private GpuTexture deferredHud3dDepthTexture;
    private GpuTexture trackedHud3dDepthTexture;
    private double deferredHud3dClearDepth;
    private boolean hud3dDrewToDepth;

    public static RenderOptGuiDepthState getInstance() {
        return INSTANCE;
    }

    public RenderOptGuiDepthState() {}

    /**
     * Returns whether Pre-GUI depth clear deferral / attachment elision is eligible this frame.
     *
     * <p>When a blur mod is loaded, elision is allowed during active gameplay
     * ({@code !hasOpenScreen}) and disabled whenever a screen is open so blur shaders that
     * inspect main depth work intact.</p>
     */
    public static boolean canElideGuiDepth(
            boolean enabled,
            boolean hasBlurMod,
            boolean hasOpenScreen,
            boolean hasPanorama) {
        if (!enabled || hasPanorama) {
            return false;
        }
        return !hasBlurMod || !hasOpenScreen;
    }

    /**
     * Returns {@code true} only when {@link #canElideGuiDepthWithGrace} actually needs a live
     * {@link System#nanoTime()} timestamp (blur mod installed AND screen open or grace active).
     */
    public boolean needsBlurTimestamp(boolean hasBlurMod, boolean hasOpenScreen) {
        return this.blurGate.needsTimestamp(hasBlurMod, hasOpenScreen);
    }

    /**
     * Stateful variant of {@link #canElideGuiDepth(boolean, boolean, boolean, boolean)} that
     * additionally honors {@link DirectSwapchainPolicy.ScreenBlurGate}'s close-grace window after
     * a screen closes so blur fade-out shaders never read an elided depth buffer.
     */
    public boolean canElideGuiDepthWithGrace(
            boolean enabled,
            boolean hasBlurMod,
            boolean hasOpenScreen,
            boolean hasPanorama,
            long nowNanos) {
        if (!enabled || hasPanorama) {
            return false;
        }
        return !this.blurGate.update(hasBlurMod, hasOpenScreen, nowNanos);
    }

    public void resetBlurGate() {
        this.blurGate.update(false, false, 0L);
    }

    /**
     * Returns whether 3D HUD has no vanilla depth consumers at all.
     */
    public static boolean shouldElide3dHudDepth(
            boolean enabled,
            boolean hasHand,
            boolean hasScreenEffects,
            boolean has3dCrosshair) {
        return enabled && !hasHand && !hasScreenEffects && !has3dCrosshair;
    }

    /**
     * Returns whether {@code GameRenderer.render3dHud()}'s standalone {@code clearDepthTexture}
     * should be deferred and fused into the first matching {@code createRenderPass} (true even
     * when {@code hasHand == true}).
     */
    public static boolean shouldDefer3dHudDepthClear(boolean enabled, boolean fusionEnabled) {
        return enabled && fusionEnabled;
    }

    /**
     * Conservative check for whether a GUI {@link RenderPipeline} reads or writes depth.
     * A {@code null} pipeline conservatively requires depth.
     */
    public static boolean pipelineNeedsDepth(RenderPipeline pipeline) {
        if (pipeline == null) {
            return true;
        }
        if (pipeline.wantsDepthTexture()) {
            return true;
        }
        DepthStencilState ds = pipeline.getDepthStencilState();
        if (ds == null) {
            return false;
        }
        return ds.writeDepth() || ds.depthTest() != CompareOp.ALWAYS_PASS;
    }

    /**
     * Scans a {@code GuiRenderer.draws} slice {@code [from, to)} and returns {@code true} if any
     * draw requires a depth attachment.
     */
    public static boolean rangeNeedsDepth(List<?> draws, int from, int to) {
        if (draws == null || from >= to) {
            return false;
        }
        int clampedFrom = Math.max(0, from);
        int clampedTo = Math.min(draws.size(), to);
        for (int i = clampedFrom; i < clampedTo; i++) {
            Object draw = draws.get(i);
            if (!(draw instanceof RenderOptGuiDrawAccess access)) {
                return true;
            }
            if (pipelineNeedsDepth(access.renderopt$pipeline())) {
                return true;
            }
        }
        return false;
    }

    // --- GUI depth phase ---

    public void deferGuiDepthClear(GpuTexture depthTexture, double clearDepth) {
        this.guiDepthClearDeferred = true;
        this.deferredGuiDepthTexture = depthTexture;
        this.deferredGuiClearDepth = clearDepth;
    }

    public boolean isGuiDepthClearDeferred() {
        return this.guiDepthClearDeferred;
    }

    public GpuTexture deferredGuiDepthTexture() {
        return this.deferredGuiDepthTexture;
    }

    public double deferredGuiClearDepth() {
        return this.deferredGuiClearDepth;
    }

    public void setCurrentGuiRangeNeedsDepth(boolean needsDepth) {
        this.guiRangeNeedsDepth = needsDepth;
    }

    public boolean currentGuiRangeNeedsDepth() {
        return this.guiRangeNeedsDepth;
    }

    /**
     * Consumes any deferred GUI depth clear for the given target texture, returning an
     * {@link OptionalDouble} clear value to fuse into {@code CommandEncoder.createRenderPass()}
     * as {@code LOAD_OP_CLEAR}, or {@code existingClearDepth} if none was deferred.
     */
    public OptionalDouble consumeGuiClearDepthIfDeferred(
            GpuTexture targetDepthTexture,
            OptionalDouble existingClearDepth) {
        if (existingClearDepth != null && existingClearDepth.isPresent()) {
            this.guiDepthClearDeferred = false;
            this.deferredGuiDepthTexture = null;
            return existingClearDepth;
        }
        if (this.guiDepthClearDeferred
                && (this.deferredGuiDepthTexture == null
                        || targetDepthTexture == null
                        || this.deferredGuiDepthTexture == targetDepthTexture)) {
            this.guiDepthClearDeferred = false;
            this.deferredGuiDepthTexture = null;
            return OptionalDouble.of(this.deferredGuiClearDepth);
        }
        return existingClearDepth != null ? existingClearDepth : OptionalDouble.empty();
    }

    public void endGuiPhase() {
        this.guiDepthClearDeferred = false;
        this.deferredGuiDepthTexture = null;
        this.deferredGuiClearDepth = 0.0;
        this.guiRangeNeedsDepth = false;
    }

    // --- 3D HUD depth phase ---

    public void begin3dHudPhase(boolean useSeparateDepth) {
        end3dHudPhase();
        this.hud3dPhaseActive = true;
        this.hud3dUseSeparateDepth = useSeparateDepth;
    }

    public boolean is3dHudPhaseActive() {
        return this.hud3dPhaseActive;
    }

    public boolean is3dHudUsingSeparateDepth() {
        return this.hud3dUseSeparateDepth;
    }

    public void defer3dHudDepthClear(GpuTexture depthTexture, double clearDepth) {
        this.hud3dPhaseActive = true;
        this.hud3dDepthClearDeferred = true;
        this.deferredHud3dDepthTexture = depthTexture;
        this.trackedHud3dDepthTexture = depthTexture;
        this.deferredHud3dClearDepth = clearDepth;
        this.hud3dDrewToDepth = false;
    }

    public boolean is3dHudDepthClearDeferred() {
        return this.hud3dDepthClearDeferred;
    }

    public GpuTexture deferred3dHudDepthTexture() {
        return this.deferredHud3dDepthTexture;
    }

    public double deferred3dHudClearDepth() {
        return this.deferredHud3dClearDepth;
    }

    public boolean hud3dDrewToDepth() {
        return this.hud3dDrewToDepth;
    }

    /**
     * Backwards-compatible overload that consumes any deferred 3D HUD depth clear without checking
     * a specific target texture.
     */
    public OptionalDouble consume3dHudClearDepthOnDraw(OptionalDouble existingClearDepth) {
        return consume3dHudClearDepthOnDraw(this.deferredHud3dDepthTexture, existingClearDepth);
    }

    /**
     * Consumes any deferred 3D HUD depth clear if {@code targetDepthTexture} matches the deferred
     * depth target, fusing it as {@code LOAD_OP_CLEAR} ({@link OptionalDouble#of(double)}) into
     * the first {@code createRenderPass} inside {@code render3dHud}/{@code renderItemInHand}.
     *
     * <p>If a render pass targets a different depth texture (or {@code null} when a specific
     * texture was deferred), the deferred clear is preserved untouched.</p>
     */
    public OptionalDouble consume3dHudClearDepthOnDraw(
            GpuTexture targetDepthTexture,
            OptionalDouble existingClearDepth) {
        if (this.hud3dDepthClearDeferred) {
            boolean matchesTarget = this.deferredHud3dDepthTexture == null
                    || this.deferredHud3dDepthTexture == targetDepthTexture;
            if (!matchesTarget) {
                return existingClearDepth != null ? existingClearDepth : OptionalDouble.empty();
            }
            this.hud3dDrewToDepth = true;
            this.hud3dDepthClearDeferred = false;
            this.deferredHud3dDepthTexture = null;
            if (existingClearDepth != null && existingClearDepth.isPresent()) {
                return existingClearDepth;
            }
            return OptionalDouble.of(this.deferredHud3dClearDepth);
        }

        if (this.trackedHud3dDepthTexture == null
                || this.trackedHud3dDepthTexture == targetDepthTexture) {
            this.hud3dDrewToDepth = true;
        }
        return existingClearDepth != null ? existingClearDepth : OptionalDouble.empty();
    }

    /**
     * Called immediately before an unwrapped 3D HUD consumer (such as
     * {@code DebugCrosshairRenderer.render}) that opens its own {@code RenderPass} against
     * {@code targetDepthTexture}.
     *
     * @return {@code true} if a deferred depth clear was still pending for
     *         {@code targetDepthTexture} and must be flushed via {@code clearDepthTexture} before
     *         the consumer draws; {@code false} if already cleared by an earlier pass or targeting
     *         a different texture.
     */
    public boolean consume3dHudDeferredClearForUnwrappedConsumer(GpuTexture targetDepthTexture) {
        if (this.hud3dDepthClearDeferred) {
            boolean matchesTarget = this.deferredHud3dDepthTexture == null
                    || this.deferredHud3dDepthTexture == targetDepthTexture;
            if (matchesTarget) {
                this.hud3dDepthClearDeferred = false;
                this.deferredHud3dDepthTexture = null;
                this.hud3dDrewToDepth = true;
                return true;
            }
            return false;
        }
        if (this.trackedHud3dDepthTexture == null
                || this.trackedHud3dDepthTexture == targetDepthTexture) {
            this.hud3dDrewToDepth = true;
        }
        return false;
    }

    /**
     * Marks that a non-wrapped 3D HUD consumer (e.g. item-in-hand or 3D crosshair) drew to depth.
     */
    public void mark3dHudDrewToDepth() {
        this.hud3dDrewToDepth = true;
    }

    /**
     * Returns {@code true} when {@code GameRenderer.integrate3DHudDepth()} can be skipped because
     * we deferred the 3D HUD depth clear and no 3D HUD pass wrote to it (avoiding blitting stale
     * previous-frame {@code hud3DTarget} depth into {@code mainRenderTarget}).
     */
    public boolean shouldSkipIntegrate3dHudDepth() {
        return this.hud3dDepthClearDeferred && !this.hud3dDrewToDepth;
    }

    /**
     * Returns {@code true} when {@code GameRenderer.integrate3DHudDepth()} can be safely skipped:
     * <ol>
     *   <li>We deferred the 3D HUD depth clear and nothing drew to 3D HUD depth, OR</li>
     *   <li>{@code integrateSkipEnabled} is {@code true} and no active {@code PostChain} reads
     *       {@code PostChain.MAIN_TARGET_ID}'s depth buffer.</li>
     * </ol>
     */
    public boolean shouldSkipIntegrate3dHudDepth(
            boolean integrateSkipEnabled,
            boolean anyPostEffectReadsMainDepth) {
        if (this.hud3dDepthClearDeferred && !this.hud3dDrewToDepth) {
            return true;
        }
        return integrateSkipEnabled && !anyPostEffectReadsMainDepth;
    }

    public void end3dHudPhase() {
        this.hud3dPhaseActive = false;
        this.hud3dUseSeparateDepth = false;
        this.hud3dDepthClearDeferred = false;
        this.deferredHud3dDepthTexture = null;
        this.trackedHud3dDepthTexture = null;
        this.deferredHud3dClearDepth = 0.0;
        this.hud3dDrewToDepth = false;
    }
}
