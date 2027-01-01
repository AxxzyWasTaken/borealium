package org.aurora.borealium.mixin.hudtext;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.ProjectionType;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.GuiRenderer;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.Projection;
import net.minecraft.client.renderer.ProjectionMatrixBuffer;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.state.WindowRenderState;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import net.minecraft.client.renderer.state.gui.GuiRenderState;
import org.aurora.borealium.hudtext.GuiRenderStateSplitAccess;
import org.aurora.borealium.hudtext.OffscreenHudCompositor;
import org.joml.Matrix4f;
import org.joml.Vector4fc;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.function.Supplier;

/**
 * Integrates Borealium's {@code 16×16} dirty-tile offscreen HUD compositor into {@link GuiRenderer}:
 * <ul>
 *   <li>On {@code COMPOSITE_CACHED} frames: appends the cached minimal merged tile quads onto a
 *       fresh stratum before {@code prepare()} so they batch into one single draw right after
 *       the live crosshair.</li>
 *   <li>On {@code REDRAW_OFFSCREEN} frames: splits {@code BEFORE_BLUR} draws at the post-crosshair
 *       stratum boundary, tracks {@code 16×16} dirty tiles and pipeline blend safety, executes
 *       live base draws onto {@code mainRenderTarget}, executes cached HUD draws onto the
 *       offscreen {@link TextureTarget} with fused {@code LOAD_OP_CLEAR (0,0,0,0)}, verifies all
 *       runtime mixin handshakes, composites only the merged dirty tiles onto
 *       {@code mainRenderTarget}, and commits cache validity only on full success.</li>
 *   <li>On {@code close()}: disposes all offscreen GPU resources cleanly.</li>
 * </ul>
 *
 * <p>Automatically stands down in {@code BorealiumMixinPlugin} when {@code gnetum} or
 * {@code exordium} is installed.</p>
 */
@Mixin(value = GuiRenderer.class, remap = false, priority = 900)
public abstract class GuiRendererHudCompositorMixin {
    @Shadow
    @Final
    private GuiRenderState renderState;

    @Shadow
    @Final
    private List<?> draws;

    @Shadow
    private int firstDrawIndexAfterBlur;

    @Shadow
    @Final
    private Projection guiProjection;

    @Shadow
    @Final
    private ProjectionMatrixBuffer guiProjectionMatrixBuffer;

    @Shadow
    private ScreenRectangle previousScissorArea;

    @Shadow
    private RenderPipeline previousPipeline;

    @Shadow
    private TextureSetup previousTextureSetup;

    @Shadow
    private StagedVertexBuffer.Draw previousDraw;

    @Shadow
    protected abstract void addElementToMesh(GuiElementRenderState element);

    @Shadow
    protected abstract void executeDrawRange(
            Supplier<String> label,
            RenderTarget renderTarget,
            GpuBufferSlice dynamicTransforms,
            int from,
            int to
    );

    @Unique
    private boolean borealium$offscreenPassActive;

    @Unique
    private boolean borealium$clearFusedThisPass;

    @Unique
    private static final Supplier<String> BOREALIUM_LIVE_BASE_LABEL = () -> "GUI live base";

    @Inject(method = "render", at = @At("HEAD"), require = 0)
    private void borealium$onGuiRenderHead(CallbackInfo ci) {
        OffscreenHudCompositor compositor = OffscreenHudCompositor.getInstance();
        compositor.markRenderHookSeen();

        OffscreenHudCompositor.FrameMode mode = compositor.activeFrameMode();
        if (mode == OffscreenHudCompositor.FrameMode.BYPASS) {
            return;
        }
        if (this.renderState == null || this.renderState.panoramaRenderState != null) {
            compositor.abortRedraw();
            compositor.endGuiRender();
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.gameRenderer == null || mc.gameRenderer.gameRenderState() == null) {
            compositor.abortRedraw();
            compositor.endGuiRender();
            return;
        }
        WindowRenderState win = mc.gameRenderer.gameRenderState().windowRenderState;
        if (win == null || win.isMinimized || win.width <= 0 || win.height <= 0 || win.guiScale <= 0) {
            compositor.abortRedraw();
            compositor.endGuiRender();
            return;
        }
        if (mode == OffscreenHudCompositor.FrameMode.COMPOSITE_CACHED) {
            compositor.appendCachedTileBlitsIfReady(this.renderState, win.width, win.height, win.guiScale);
        }
    }

    @Inject(method = "render", at = @At("RETURN"), require = 0)
    private void borealium$onGuiRenderReturn(CallbackInfo ci) {
        OffscreenHudCompositor.getInstance().endGuiRender();
    }

    @Inject(method = "addElementsToMeshes", at = @At("HEAD"), cancellable = true, require = 0)
    private void borealium$splitBeforeBlurMeshes(GuiRenderState.TraverseRange range, CallbackInfo ci) {
        if (range != GuiRenderState.TraverseRange.BEFORE_BLUR) {
            return;
        }
        OffscreenHudCompositor compositor = OffscreenHudCompositor.getInstance();
        if (compositor.activeFrameMode() != OffscreenHudCompositor.FrameMode.REDRAW_OFFSCREEN) {
            return;
        }
        if (!(this.renderState instanceof GuiRenderStateSplitAccess splitAccess)) {
            compositor.latchHandshakeFailure("GuiRenderStateSplitMixin");
            return;
        }

        Minecraft mc = Minecraft.getInstance();
        WindowRenderState win = (mc != null && mc.gameRenderer != null && mc.gameRenderer.gameRenderState() != null)
                ? mc.gameRenderer.gameRenderState().windowRenderState
                : null;
        if (win == null || win.isMinimized || win.width <= 0 || win.height <= 0 || win.guiScale <= 0) {
            compositor.abortRedraw();
            return;
        }

        if (!this.renderState.isHudHidden && compositor.hudSplitStratumRaw() < 0) {
            compositor.latchHandshakeFailure("HudHudCompositorMixin.extractRenderState");
            return;
        }

        compositor.beginRedrawMeshBuild(win.width, win.height, win.guiScale);
        this.previousScissorArea = null;
        this.previousPipeline = null;
        this.previousTextureSetup = null;
        this.previousDraw = null;

        int splitStratum = compositor.hudSplitStratumOrDefault();
        boolean splitOk = splitAccess.borealium$forEachBeforeBlurWithSplit(
                splitStratum,
                element -> {
                    compositor.observeElement(element);
                    this.addElementToMesh(element);
                },
                () -> {
                    // Force a clean draw boundary between live base and cached offscreen HUD draws.
                    this.previousScissorArea = null;
                    this.previousPipeline = null;
                    this.previousTextureSetup = null;
                    this.previousDraw = null;
                    compositor.onEnterCachedRegion(this.draws.size());
                });
        if (splitOk) {
            compositor.markSplitWrapperConfirmed();
        } else {
            compositor.latchHandshakeFailure("GuiRenderStateSplitMixin.traverse");
        }
        ci.cancel();
    }

    @Inject(method = "draw", at = @At("HEAD"), cancellable = true, require = 0)
    private void borealium$drawOffscreenHudAndComposite(CallbackInfo ci) {
        OffscreenHudCompositor compositor = OffscreenHudCompositor.getInstance();
        if (compositor.activeFrameMode() != OffscreenHudCompositor.FrameMode.REDRAW_OFFSCREEN) {
            return;
        }
        int totalDraws = this.draws.size();
        if (compositor.isOffscreenAborted()
                || compositor.isHandshakeFailed()
                || this.firstDrawIndexAfterBlur < totalDraws
                || (this.renderState != null && this.renderState.panoramaRenderState != null)) {
            compositor.abortRedraw();
            return;
        }

        if (totalDraws == 0) {
            compositor.buildRedrawTiles(false);
            compositor.commitRedrawResult();
            ci.cancel();
            return;
        }

        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.gameRenderer == null || mc.gameRenderer.gameRenderState() == null) {
            compositor.abortRedraw();
            return;
        }
        WindowRenderState win = mc.gameRenderer.gameRenderState().windowRenderState;
        if (win == null || win.isMinimized || win.width <= 0 || win.height <= 0 || win.guiScale <= 0) {
            compositor.abortRedraw();
            return;
        }

        int splitIdx = Math.max(0, Math.min(compositor.hudSplitDrawIndex(), totalDraws));
        boolean hasCachedDraws = splitIdx < totalDraws;
        TextureTarget offscreenTarget = null;
        if (hasCachedDraws) {
            offscreenTarget = compositor.ensureOffscreenTarget(
                    win.width, win.height, compositor.offscreenNeedsDepth());
            if (offscreenTarget == null) {
                compositor.abortRedraw();
                return;
            }
        }

        // Exact vanilla projection & dynamic transform setup from GuiRenderer.draw()
        this.guiProjection.setupOrtho(
                1000.0f,
                11000.0f,
                (float) win.width / (float) win.guiScale,
                (float) win.height / (float) win.guiScale,
                true);
        RenderSystem.setProjectionMatrix(
                this.guiProjectionMatrixBuffer.getBuffer(this.guiProjection),
                ProjectionType.ORTHOGRAPHIC);
        RenderTarget mainTarget = mc.gameRenderer.mainRenderTarget();
        GpuBufferSlice dynamicTransforms = RenderSystem.getDynamicUniforms()
                .writeTransform(new Matrix4f().setTranslation(0.0f, 0.0f, -11000.0f));

        // 1. Render live base draws (cameraOverlays + INVERT crosshair) directly onto mainRenderTarget.
        if (splitIdx > 0) {
            this.executeDrawRange(BOREALIUM_LIVE_BASE_LABEL, mainTarget, dynamicTransforms, 0, splitIdx);
        }

        // 2. Render cacheable HUD draws into offscreenTarget with fused LOAD_OP_CLEAR (0,0,0,0),
        //    verify clear-fusion fired, merge 16x16 dirty tiles, composite onto mainRenderTarget,
        //    and commit cache validity ONLY after composite succeeds.
        if (hasCachedDraws) {
            this.borealium$clearFusedThisPass = false;
            this.borealium$offscreenPassActive = true;
            try {
                this.executeDrawRange(
                        OffscreenHudCompositor.offscreenPassLabel(),
                        offscreenTarget,
                        dynamicTransforms,
                        splitIdx,
                        totalDraws);
            } finally {
                this.borealium$offscreenPassActive = false;
            }

            if (!this.borealium$clearFusedThisPass) {
                // Fused clear hook did not fire: fall back immediately to drawing cached range
                // directly onto mainTarget and latch permanent BYPASS so stale offscreen never smears.
                this.executeDrawRange(BOREALIUM_LIVE_BASE_LABEL, mainTarget, dynamicTransforms, splitIdx, totalDraws);
                compositor.latchHandshakeFailure("GuiRendererHudCompositorMixin.createRenderPass");
                ci.cancel();
                return;
            }

            compositor.buildRedrawTiles(true);
            boolean composited = compositor.compositeMergedTilesImmediate(
                    mainTarget, dynamicTransforms, win.width, win.height, win.guiScale);
            if (composited) {
                compositor.commitRedrawResult();
            } else {
                this.executeDrawRange(BOREALIUM_LIVE_BASE_LABEL, mainTarget, dynamicTransforms, splitIdx, totalDraws);
                compositor.abortRedraw();
            }
        } else {
            compositor.buildRedrawTiles(false);
            compositor.commitRedrawResult();
        }

        ci.cancel();
    }

    @WrapOperation(
            method = "executeDrawRange",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;createRenderPass(Ljava/util/function/Supplier;Lcom/mojang/renderpearl/api/textures/GpuTextureView;Ljava/util/Optional;Lcom/mojang/renderpearl/api/textures/GpuTextureView;Ljava/util/OptionalDouble;)Lcom/mojang/renderpearl/api/commands/RenderPass;"
            ),
            require = 0
    )
    private RenderPass borealium$fuseOffscreenHudClear(
            CommandEncoder encoder,
            Supplier<String> label,
            GpuTextureView colorView,
            Optional<Vector4fc> colorClear,
            GpuTextureView depthView,
            OptionalDouble depthClear,
            Operation<RenderPass> original
    ) {
        if (this.borealium$offscreenPassActive) {
            this.borealium$clearFusedThisPass = true;
            OffscreenHudCompositor.getInstance().markClearFusionConfirmed();
            Optional<Vector4fc> fusedColorClear = Optional.of(OffscreenHudCompositor.TRANSPARENT_CLEAR);
            OptionalDouble fusedDepthClear = depthView != null ? OptionalDouble.of(0.0) : OptionalDouble.empty();
            return original.call(encoder, label, colorView, fusedColorClear, depthView, fusedDepthClear);
        }
        return original.call(encoder, label, colorView, colorClear, depthView, depthClear);
    }

    @Inject(method = "close", at = @At("HEAD"), require = 0)
    private void borealium$disposeHudCompositorOnClose(CallbackInfo ci) {
        OffscreenHudCompositor.getInstance().disposeGpuResources();
    }
}
