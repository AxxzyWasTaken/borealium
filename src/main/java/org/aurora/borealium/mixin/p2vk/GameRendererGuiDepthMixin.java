package org.aurora.borealium.mixin.p2vk;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.textures.GpuTexture;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.state.GameRenderState;
import org.aurora.borealium.compat.ModCompatMatrix;
import org.aurora.borealium.vk2.GuiDepthElisionHelper;
import org.aurora.borealium.vk2.VulkanCommandEncoderVk2Access;
import org.aurora.borealium.vk2.VulkanEncoderResolver;
import org.aurora.borealium.vk2.VulkanFastPathConfig;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Eliminates the dead pre-GUI 32-bit depth clear in {@code GameRenderer.render()} when
 * dynamic rendering is active, no blur post-process mod is loaded, and no title-screen
 * panorama is active (falling back lazily via {@code LOAD_OP_CLEAR} if any modded GUI
 * pipeline requests depth).
 */
@Mixin(value = GameRenderer.class, remap = false)
public abstract class GameRendererGuiDepthMixin {
    @Shadow
    @Final
    private GameRenderState gameRenderState;

    @WrapOperation(
            method = "render",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;clearDepthTexture(Lcom/mojang/renderpearl/api/textures/GpuTexture;D)V"
            ),
            require = 0
    )
    private void borealium$deferPreGuiDepthClear(
            CommandEncoder encoder,
            GpuTexture depthTexture,
            double clearDepth,
            Operation<Void> original) {
        VulkanCommandEncoderVk2Access encAccess = VulkanEncoderResolver.unwrap(encoder);
        if (encAccess != null
                && encAccess.vk2$hasDynamicRendering()
                && VulkanFastPathConfig.isGuiDepthElisionEnabled()
                && !ModCompatMatrix.hasBlurModSafe()
                && this.gameRenderState != null
                && this.gameRenderState.guiRenderState != null
                && this.gameRenderState.guiRenderState.panoramaRenderState == null) {
            GuiDepthElisionHelper.markPreGuiDepthClearDeferred(depthTexture, clearDepth);
            return;
        }
        original.call(encoder, depthTexture, clearDepth);
    }

    @Inject(
            method = "render",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/gui/render/GuiRenderer;endFrame()V",
                    shift = At.Shift.AFTER
            ),
            require = 0
    )
    private void borealium$endGuiDepthPhaseAfterGui(CallbackInfo ci) {
        GuiDepthElisionHelper.endGuiPhase();
    }

    @Inject(method = "render", at = @At("RETURN"), require = 0)
    private void borealium$endGuiDepthPhaseOnReturn(CallbackInfo ci) {
        GuiDepthElisionHelper.endGuiPhase();
    }
}
