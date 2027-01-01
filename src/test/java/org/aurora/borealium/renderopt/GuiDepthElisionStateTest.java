package org.aurora.borealium.renderopt;

import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.GpuTexture;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;

import static org.junit.jupiter.api.Assertions.*;

final class GuiDepthElisionStateTest {

    @Test
    void dynamicBlurGateAllowsActiveGameplayHudAndPreservesOpenScreens() {
        // Active gameplay HUD (screen == null): elide even when blur/polyblur is loaded!
        assertTrue(RenderOptGuiDepthState.canElideGuiDepth(true, true, false, false));
        assertTrue(RenderOptGuiDepthState.canElideGuiDepth(true, false, false, false));

        // Open screen (pause/inventory) with blur mod: preserve depth intact.
        assertFalse(RenderOptGuiDepthState.canElideGuiDepth(true, true, true, false));
        // Open screen without blur mod: still eligible for depth elision.
        assertTrue(RenderOptGuiDepthState.canElideGuiDepth(true, false, true, false));

        // Panorama or disabled Borealium: never elide.
        assertFalse(RenderOptGuiDepthState.canElideGuiDepth(true, false, false, true));
        assertFalse(RenderOptGuiDepthState.canElideGuiDepth(false, false, false, false));

        // Stateful close-grace gate: active during gameplay, blocked during open screen and 1s fade-out grace.
        RenderOptGuiDepthState state = new RenderOptGuiDepthState();
        long t0 = 5_000_000_000L;
        assertTrue(state.canElideGuiDepthWithGrace(true, true, false, false, t0));
        assertFalse(state.canElideGuiDepthWithGrace(true, true, true, false, t0 + 16_000_000L));
        assertFalse(state.canElideGuiDepthWithGrace(true, true, false, false, t0 + 16_000_000L + 500_000_000L));
        assertTrue(state.canElideGuiDepthWithGrace(true, true, false, false, t0 + 16_000_000L + 1_000_000_000L));
        state.resetBlurGate();
    }

    @Test
    void pipelineAndRangeDepthClassificationIsConservativeAndExact() {
        assertTrue(RenderOptGuiDepthState.pipelineNeedsDepth(null));

        RenderPipeline noDepth = RenderPipeline.builder()
                .withLocation(Identifier.fromNamespaceAndPath("borealium", "test_gui_no_depth"))
                .withVertexShader(Identifier.fromNamespaceAndPath("minecraft", "core/gui"))
                .withFragmentShader(Identifier.fromNamespaceAndPath("minecraft", "core/gui"))
                .withPrimitiveTopology(PrimitiveTopology.QUADS)
                .withDepthStencilState(Optional.empty())
                .build();
        assertFalse(RenderOptGuiDepthState.pipelineNeedsDepth(noDepth));
        assertFalse(RenderOptGuiDepthState.pipelineNeedsDepth(RenderPipelines.GUI));
        assertFalse(RenderOptGuiDepthState.pipelineNeedsDepth(RenderPipelines.GUI_TEXTURED));

        RenderPipeline withDepth = RenderPipeline.builder()
                .withLocation(Identifier.fromNamespaceAndPath("borealium", "test_gui_with_depth"))
                .withVertexShader(Identifier.fromNamespaceAndPath("minecraft", "core/gui"))
                .withFragmentShader(Identifier.fromNamespaceAndPath("minecraft", "core/gui"))
                .withPrimitiveTopology(PrimitiveTopology.QUADS)
                .withDepthStencilState(new DepthStencilState(CompareOp.LESS_THAN_OR_EQUAL, true))
                .build();
        assertTrue(RenderOptGuiDepthState.pipelineNeedsDepth(withDepth));

        RenderOptGuiDrawAccess flatDraw = () -> noDepth;
        RenderOptGuiDrawAccess depthDraw = () -> withDepth;

        List<Object> draws = List.of(flatDraw, flatDraw, depthDraw, flatDraw);
        assertFalse(RenderOptGuiDepthState.rangeNeedsDepth(draws, 0, 2));
        assertTrue(RenderOptGuiDepthState.rangeNeedsDepth(draws, 0, 3));
        assertTrue(RenderOptGuiDepthState.rangeNeedsDepth(draws, 2, 4));
        assertFalse(RenderOptGuiDepthState.rangeNeedsDepth(draws, 3, 4));
        assertFalse(RenderOptGuiDepthState.rangeNeedsDepth(draws, 2, 2));

        // Unknown non-duck object must conservatively require depth.
        assertTrue(RenderOptGuiDepthState.rangeNeedsDepth(List.of(flatDraw, "unexpected"), 0, 2));
    }

    @Test
    void deferredPreGuiDepthClearFusesOnceIntoLoadOpClear() {
        RenderOptGuiDepthState state = new RenderOptGuiDepthState();
        GpuTexture mainDepth = stubTexture();
        GpuTexture otherDepth = stubTexture();

        state.deferGuiDepthClear(mainDepth, 0.0);
        assertTrue(state.isGuiDepthClearDeferred());

        // Different texture does not consume mainDepth's deferred clear.
        OptionalDouble untouched = state.consumeGuiClearDepthIfDeferred(otherDepth, OptionalDouble.empty());
        assertTrue(untouched.isEmpty());
        assertTrue(state.isGuiDepthClearDeferred());

        // Matching texture consumes and fuses LOAD_OP_CLEAR(0.0).
        OptionalDouble fused = state.consumeGuiClearDepthIfDeferred(mainDepth, OptionalDouble.empty());
        assertTrue(fused.isPresent());
        assertEquals(0.0, fused.getAsDouble());
        assertFalse(state.isGuiDepthClearDeferred());

        // Second pass in same frame gets LOAD (empty), not a duplicate clear.
        OptionalDouble second = state.consumeGuiClearDepthIfDeferred(mainDepth, OptionalDouble.empty());
        assertTrue(second.isEmpty());

        // Explicit existing clear overrides and cancels deferred flag.
        state.deferGuiDepthClear(mainDepth, 0.0);
        OptionalDouble explicit = state.consumeGuiClearDepthIfDeferred(mainDepth, OptionalDouble.of(1.0));
        assertEquals(1.0, explicit.orElseThrow());
        assertFalse(state.isGuiDepthClearDeferred());

        state.deferGuiDepthClear(mainDepth, 0.0);
        state.endGuiPhase();
        assertFalse(state.isGuiDepthClearDeferred());
    }

    @Test
    void hud3dDepthFusionWorksForHasHandTrueAndFalseAndMatchesTargetTexture() {
        assertTrue(RenderOptGuiDepthState.shouldDefer3dHudDepthClear(true, true));
        assertFalse(RenderOptGuiDepthState.shouldDefer3dHudDepthClear(false, true));
        assertFalse(RenderOptGuiDepthState.shouldDefer3dHudDepthClear(true, false));

        // Legacy classification helper remains intact.
        assertTrue(RenderOptGuiDepthState.shouldElide3dHudDepth(true, false, false, false));
        assertFalse(RenderOptGuiDepthState.shouldElide3dHudDepth(true, true, false, false));

        RenderOptGuiDepthState state = new RenderOptGuiDepthState();
        GpuTexture mainDepth = stubTexture();
        GpuTexture unrelatedDepth = stubTexture();

        // Gameplay frame with hasHand == true: clear is ALWAYS deferred, then fused into Hand's createRenderPass.
        state.begin3dHudPhase(false);
        assertTrue(state.is3dHudPhaseActive());
        state.defer3dHudDepthClear(mainDepth, 0.0);
        assertTrue(state.is3dHudDepthClearDeferred());
        assertFalse(state.hud3dDrewToDepth());

        // Unrelated depth texture or null must NOT consume mainDepth's deferred clear.
        assertTrue(state.consume3dHudClearDepthOnDraw(unrelatedDepth, OptionalDouble.empty()).isEmpty());
        assertTrue(state.consume3dHudClearDepthOnDraw(null, OptionalDouble.empty()).isEmpty());
        assertTrue(state.is3dHudDepthClearDeferred());
        assertFalse(state.hud3dDrewToDepth());

        // First matching pass (Hand) fuses OptionalDouble.of(0.0) (LOAD_OP_CLEAR).
        OptionalDouble handClear = state.consume3dHudClearDepthOnDraw(mainDepth, OptionalDouble.empty());
        assertEquals(OptionalDouble.of(0.0), handClear);
        assertFalse(state.is3dHudDepthClearDeferred());
        assertTrue(state.hud3dDrewToDepth());

        // Second matching pass (Screen Effects) receives LOAD (empty) without double-clearing!
        OptionalDouble screenEffectsClear = state.consume3dHudClearDepthOnDraw(mainDepth, OptionalDouble.empty());
        assertTrue(screenEffectsClear.isEmpty());

        // Subsequent 3D crosshair does NOT need to flush clear because Hand already cleared depth.
        assertFalse(state.consume3dHudDeferredClearForUnwrappedConsumer(mainDepth));

        // Clean exit resets all state.
        state.end3dHudPhase();
        assertFalse(state.is3dHudPhaseActive());
        assertFalse(state.is3dHudDepthClearDeferred());
        assertFalse(state.hud3dDrewToDepth());
        assertNull(state.deferred3dHudDepthTexture());
    }

    @Test
    void hud3dUnwrapped3dCrosshairFlushesDeferredClearWhenHandDidNotDraw() {
        RenderOptGuiDepthState state = new RenderOptGuiDepthState();
        GpuTexture hudDepth = stubTexture();
        GpuTexture otherDepth = stubTexture();

        state.begin3dHudPhase(true);
        state.defer3dHudDepthClear(hudDepth, 0.0);

        // Unrelated target does not flush.
        assertFalse(state.consume3dHudDeferredClearForUnwrappedConsumer(otherDepth));
        assertTrue(state.is3dHudDepthClearDeferred());

        // Matching target flushes once and marks depth written.
        assertTrue(state.consume3dHudDeferredClearForUnwrappedConsumer(hudDepth));
        assertFalse(state.is3dHudDepthClearDeferred());
        assertTrue(state.hud3dDrewToDepth());

        // Calling again does not flush twice.
        assertFalse(state.consume3dHudDeferredClearForUnwrappedConsumer(hudDepth));

        state.end3dHudPhase();
    }

    @Test
    void hud3dIntegrateDepthSkipVsKeepMatrixWithSeparateDepth() {
        RenderOptGuiDepthState state = new RenderOptGuiDepthState();
        GpuTexture hud3dDepth = stubTexture();

        // Case 1: Nothing drew in render3dHud (hasHand=false, no screen effects, no 3d crosshair)
        // -> skip integrate3DHudDepth() EVEN IF a post-effect reads mainDepth (avoid stale hud3DTarget depth).
        state.begin3dHudPhase(true);
        state.defer3dHudDepthClear(hud3dDepth, 0.0);
        assertTrue(state.shouldSkipIntegrate3dHudDepth());
        assertTrue(state.shouldSkipIntegrate3dHudDepth(true, true));
        assertTrue(state.shouldSkipIntegrate3dHudDepth(false, true));
        state.end3dHudPhase();
        assertFalse(state.shouldSkipIntegrate3dHudDepth());

        // Case 2: hasHand == true (Hand fused LOAD_OP_CLEAR and drew to hud3DTarget depth),
        // AND NO active PostChain reads MAIN_TARGET_ID depth -> SKIP integrate3DHudDepth()!
        state.begin3dHudPhase(true);
        state.defer3dHudDepthClear(hud3dDepth, 0.0);
        assertEquals(OptionalDouble.of(0.0), state.consume3dHudClearDepthOnDraw(hud3dDepth, OptionalDouble.empty()));
        assertFalse(state.shouldSkipIntegrate3dHudDepth()); // drew to depth
        assertTrue(state.shouldSkipIntegrate3dHudDepth(true, false));

        // Case 3: Same frame, but an active PostChain DOES read MAIN_TARGET_ID depth -> KEEP integrate3DHudDepth()!
        assertFalse(state.shouldSkipIntegrate3dHudDepth(true, true));

        // Case 4: Same frame, no post-effect reads mainDepth, but kill-switch disabled -> KEEP integrate3DHudDepth()!
        assertFalse(state.shouldSkipIntegrate3dHudDepth(false, false));

        // Clean reset on exception/exit.
        state.end3dHudPhase();
        assertFalse(state.is3dHudPhaseActive());
        assertFalse(state.hud3dDrewToDepth());
    }

    private static GpuTexture stubTexture() {
        return (GpuTexture) Proxy.newProxyInstance(
                GpuTexture.class.getClassLoader(),
                new Class<?>[] { GpuTexture.class },
                (proxy, method, args) -> {
                    if ("equals".equals(method.getName())) {
                        return proxy == args[0];
                    }
                    if ("hashCode".equals(method.getName())) {
                        return System.identityHashCode(proxy);
                    }
                    return null;
                });
    }
}
