package org.aurora.borealium.mixin.renderopt;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.DebugCrosshairRenderer;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.PostChain;
import net.minecraft.client.renderer.state.GameRenderState;
import net.minecraft.client.renderer.state.OptionsRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.PlayerRenderState;
import org.aurora.borealium.renderopt.GameRendererPostEffectAccess;
import org.aurora.borealium.renderopt.PostEffectDepthInspector;
import org.aurora.borealium.renderopt.RenderOptConfig;
import org.aurora.borealium.renderopt.RenderOptGuiDepthState;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.function.Supplier;

/**
 * Win #5 mixin on {@link GameRenderer} (legacy-VK-1.2-safe, works on BOTH Polydium and Standalone):
 * <ul>
 *   <li>Defers the standalone pre-GUI {@code clearDepthTexture(mainRenderTarget.depth, 0.0)} in
 *       {@code GameRenderer.render()} using a dynamic per-frame {@code minecraft.screen == null}
 *       gate when a blur mod is present.</li>
 *   <li>Always defers {@code GameRenderer.render3dHud()}'s standalone {@code clearDepthTexture}
 *       (including {@code hasHand == true} gameplay frames) and fuses it as
 *       {@code LOAD_OP_CLEAR} ({@code OptionalDouble.of(0.0)}) into the first matching
 *       {@code createRenderPass} inside {@code renderItemInHand} or {@code render3dHud}, with
 *       automatic flush before {@code DebugCrosshairRenderer.render} if still deferred and
 *       exception-safe cleanup via {@code try/finally}.</li>
 *   <li>Skips {@code integrate3DHudDepth()} when {@code useSeparateDepth == true} if either
 *       nothing drew to 3D HUD depth OR no active {@link PostChain} in {@code appliedPostEffects}
 *       reads {@link PostChain#MAIN_TARGET_ID}'s depth buffer.</li>
 * </ul>
 */
@Mixin(value = GameRenderer.class, remap = false, priority = 950)
public abstract class GameRendererGuiDepthOptMixin implements GameRendererPostEffectAccess {

    @Shadow
    @Final
    private Minecraft minecraft;

    @Shadow
    @Final
    private GameRenderState gameRenderState;

    @Shadow
    @Final
    private RenderTarget mainRenderTarget;

    @Shadow
    @Final
    private List<PostChain> appliedPostEffects;

    @Override
    public boolean renderopt$anyPostEffectReadsMainDepth() {
        return PostEffectDepthInspector.anyPostEffectReadsMainDepth(this.appliedPostEffects);
    }

    @WrapOperation(
            method = "render",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;clearDepthTexture(Lcom/mojang/renderpearl/api/textures/GpuTexture;D)V"),
            require = 0)
    private void renderopt$deferPreGuiDepthClear(
            CommandEncoder encoder,
            GpuTexture depthTexture,
            double clearDepth,
            Operation<Void> original) {
        boolean enabled = RenderOptConfig.isEnabled();
        boolean hasPanorama = this.gameRenderState != null
                && this.gameRenderState.guiRenderState != null
                && this.gameRenderState.guiRenderState.panoramaRenderState != null;
        boolean hasBlurMod = RenderOptConfig.hasBlurModSafe();
        boolean hasOpenScreen = hasBlurMod
                && this.minecraft != null
                && this.minecraft.gui != null
                && (this.minecraft.gui.screen() != null || this.minecraft.gui.overlay() != null);
        RenderOptGuiDepthState state = RenderOptGuiDepthState.getInstance();
        long nowNanos = (enabled && !hasPanorama && state.needsBlurTimestamp(hasBlurMod, hasOpenScreen))
                ? System.nanoTime()
                : 0L;
        boolean eligible = state.canElideGuiDepthWithGrace(
                enabled,
                hasBlurMod,
                hasOpenScreen,
                hasPanorama,
                nowNanos);
        if (eligible
                && this.mainRenderTarget != null
                && depthTexture == this.mainRenderTarget.getDepthTexture()) {
            state.deferGuiDepthClear(depthTexture, clearDepth);
            return;
        }
        original.call(encoder, depthTexture, clearDepth);
    }

    @Inject(method = "render", at = @At("RETURN"), require = 0)
    private void renderopt$endGuiDepthPhase(CallbackInfo ci) {
        RenderOptGuiDepthState state = RenderOptGuiDepthState.getInstance();
        state.endGuiPhase();
        state.end3dHudPhase();
    }

    @WrapOperation(
            method = "renderLevel",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/GameRenderer;render3dHud(Lnet/minecraft/client/renderer/state/level/CameraRenderState;Lnet/minecraft/client/renderer/state/level/PlayerRenderState;Lnet/minecraft/client/renderer/state/OptionsRenderState;Z)V"),
            require = 0)
    private void renderopt$guard3dHudLifecycle(
            GameRenderer instance,
            CameraRenderState cameraState,
            PlayerRenderState playerState,
            OptionsRenderState optionsState,
            boolean useSeparateDepth,
            Operation<Void> original) {
        try {
            original.call(instance, cameraState, playerState, optionsState, useSeparateDepth);
        } finally {
            RenderOptGuiDepthState.getInstance().end3dHudPhase();
        }
    }

    @Inject(method = "render3dHud", at = @At("HEAD"), require = 0)
    private void renderopt$begin3dHudPhase(
            CameraRenderState cameraState,
            PlayerRenderState playerState,
            OptionsRenderState optionsState,
            boolean useSeparateDepth,
            CallbackInfo ci) {
        RenderOptGuiDepthState.getInstance().begin3dHudPhase(useSeparateDepth);
    }

    @WrapOperation(
            method = "render3dHud",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;clearDepthTexture(Lcom/mojang/renderpearl/api/textures/GpuTexture;D)V"),
            require = 0)
    private void renderopt$defer3dHudDepthClear(
            CommandEncoder encoder,
            GpuTexture depthTexture,
            double clearDepth,
            Operation<Void> original) {
        if (RenderOptGuiDepthState.shouldDefer3dHudDepthClear(
                RenderOptConfig.isEnabled(),
                RenderOptConfig.isHud3dDepthFusionEnabled())) {
            RenderOptGuiDepthState.getInstance().defer3dHudDepthClear(depthTexture, clearDepth);
            return;
        }
        original.call(encoder, depthTexture, clearDepth);
    }

    @WrapOperation(
            method = { "render3dHud", "renderItemInHand" },
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;createRenderPass(Ljava/util/function/Supplier;Lcom/mojang/renderpearl/api/textures/GpuTextureView;Ljava/util/Optional;Lcom/mojang/renderpearl/api/textures/GpuTextureView;Ljava/util/OptionalDouble;)Lcom/mojang/renderpearl/api/commands/RenderPass;"),
            require = 0)
    private RenderPass renderopt$fuse3dHudClearIntoFirstPass(
            CommandEncoder encoder,
            Supplier<String> name,
            GpuTextureView colorView,
            Optional<Vector4f> clearColor,
            GpuTextureView depthView,
            OptionalDouble clearDepth,
            Operation<RenderPass> original) {
        OptionalDouble effectiveClear = clearDepth;
        if (depthView != null) {
            effectiveClear = RenderOptGuiDepthState.getInstance()
                    .consume3dHudClearDepthOnDraw(depthView.texture(), clearDepth);
        }
        return original.call(encoder, name, colorView, clearColor, depthView, effectiveClear);
    }

    @WrapOperation(
            method = "render3dHud",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/DebugCrosshairRenderer;render(Lnet/minecraft/client/renderer/state/level/CameraRenderState;ILcom/mojang/renderpearl/api/textures/GpuTextureView;Lcom/mojang/renderpearl/api/textures/GpuTextureView;)V"),
            require = 0)
    private void renderopt$flushDeferredClearBefore3dCrosshair(
            DebugCrosshairRenderer renderer,
            CameraRenderState cameraState,
            int guiScale,
            GpuTextureView colorView,
            GpuTextureView depthView,
            Operation<Void> original) {
        if (depthView != null) {
            RenderOptGuiDepthState state = RenderOptGuiDepthState.getInstance();
            GpuTexture deferredTexture = state.deferred3dHudDepthTexture();
            double deferredClearDepth = state.deferred3dHudClearDepth();
            if (state.consume3dHudDeferredClearForUnwrappedConsumer(depthView.texture())) {
                GpuTexture targetTexture = deferredTexture != null ? deferredTexture : depthView.texture();
                if (targetTexture != null) {
                    RenderSystem.getDevice()
                            .createCommandEncoder()
                            .clearDepthTexture(targetTexture, deferredClearDepth);
                }
            }
        }
        original.call(renderer, cameraState, guiScale, colorView, depthView);
    }

    @WrapOperation(
            method = "render3dHud",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/GameRenderer;integrate3DHudDepth()V"),
            require = 0)
    private void renderopt$skipIntegrate3dHudDepthIfUnused(
            GameRenderer instance,
            Operation<Void> original) {
        boolean integrateSkipEnabled = RenderOptConfig.isEnabled()
                && RenderOptConfig.isHud3dIntegrateSkipEnabled();
        boolean anyPostReadsMainDepth = integrateSkipEnabled
                && PostEffectDepthInspector.anyPostEffectReadsMainDepth(this.appliedPostEffects);
        if (RenderOptGuiDepthState.getInstance()
                .shouldSkipIntegrate3dHudDepth(integrateSkipEnabled, anyPostReadsMainDepth)) {
            return;
        }
        original.call(instance);
    }

    @Inject(method = "render3dHud", at = @At("RETURN"), require = 0)
    private void renderopt$end3dHudPhase(CallbackInfo ci) {
        RenderOptGuiDepthState.getInstance().end3dHudPhase();
    }
}
