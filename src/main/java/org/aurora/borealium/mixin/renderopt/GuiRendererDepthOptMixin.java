package org.aurora.borealium.mixin.renderopt;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.render.GuiRenderer;
import org.aurora.borealium.renderopt.RenderOptConfig;
import org.aurora.borealium.renderopt.RenderOptGuiDepthState;
import org.aurora.borealium.vk2.VulkanCommandEncoderVk2Access;
import org.aurora.borealium.vk2.VulkanEncoderResolver;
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
 * Win #5 mixin on {@link GuiRenderer} (legacy-VK-1.2-safe, works on BOTH Polydium and Standalone):
 * <ul>
 *   <li>Defers the post-blur {@code clearDepthTexture} in {@code GuiRenderer.draw()} when the
 *       post-blur draw slice needs no depth attachment (and no blur mod is blocking).</li>
 *   <li>In {@code GuiRenderer.executeDrawRange()}, inspects the draw range's pipelines via
 *       {@link org.aurora.borealium.renderopt.RenderOptGuiDrawAccess}. When no draw in the range
 *       reads or writes depth, passes {@code depthTextureView = null, OptionalDouble.empty()} so
 *       RenderPearl omits the {@code D32_FLOAT} attachment completely. When a draw does need
 *       depth, lazily fuses any deferred clear into {@code createRenderPass()} as
 *       {@code OptionalDouble.of(clearDepth)} ({@code LOAD_OP_CLEAR}).</li>
 * </ul>
 */
@Mixin(value = GuiRenderer.class, remap = false, priority = 950)
public abstract class GuiRendererDepthOptMixin {

    @Shadow
    @Final
    private List<?> draws;

    @Shadow
    private int firstDrawIndexAfterBlur;

    @WrapOperation(
            method = "draw",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;clearDepthTexture(Lcom/mojang/renderpearl/api/textures/GpuTexture;D)V"),
            require = 0)
    private void renderopt$deferPostBlurDepthClear(
            CommandEncoder encoder,
            GpuTexture depthTexture,
            double clearDepth,
            Operation<Void> original) {
        boolean enabled = RenderOptConfig.isEnabled();
        boolean hasBlurMod = RenderOptConfig.hasBlurModSafe();
        boolean hasOpenScreen = false;
        if (hasBlurMod) {
            Minecraft mc = Minecraft.getInstance();
            hasOpenScreen = mc != null
                    && mc.gui != null
                    && (mc.gui.screen() != null || mc.gui.overlay() != null);
        }
        RenderOptGuiDepthState state = RenderOptGuiDepthState.getInstance();
        long nowNanos = (enabled && state.needsBlurTimestamp(hasBlurMod, hasOpenScreen))
                ? System.nanoTime()
                : 0L;
        boolean eligible = state.canElideGuiDepthWithGrace(
                enabled,
                hasBlurMod,
                hasOpenScreen,
                false,
                nowNanos);
        if (eligible && !RenderOptGuiDepthState.rangeNeedsDepth(
                this.draws,
                this.firstDrawIndexAfterBlur,
                this.draws.size())) {
            state.deferGuiDepthClear(depthTexture, clearDepth);
            return;
        }
        original.call(encoder, depthTexture, clearDepth);
    }

    @Inject(method = "executeDrawRange", at = @At("HEAD"), require = 0)
    private void renderopt$classifyDrawRangeDepth(
            Supplier<String> name,
            RenderTarget target,
            GpuBufferSlice dynamicTransforms,
            int from,
            int to,
            CallbackInfo ci) {
        boolean needsDepth = RenderOptGuiDepthState.rangeNeedsDepth(this.draws, from, to);
        RenderOptGuiDepthState.getInstance().setCurrentGuiRangeNeedsDepth(needsDepth);
    }

    @WrapOperation(
            method = "executeDrawRange",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;createRenderPass(Ljava/util/function/Supplier;Lcom/mojang/renderpearl/api/textures/GpuTextureView;Ljava/util/Optional;Lcom/mojang/renderpearl/api/textures/GpuTextureView;Ljava/util/OptionalDouble;)Lcom/mojang/renderpearl/api/commands/RenderPass;"),
            require = 0)
    private RenderPass renderopt$elideOrFuseGuiDepthAttachment(
            CommandEncoder encoder,
            Supplier<String> name,
            GpuTextureView colorView,
            Optional<Vector4f> clearColor,
            GpuTextureView depthView,
            OptionalDouble clearDepth,
            Operation<RenderPass> original) {
        if (depthView == null || !RenderOptConfig.isEnabled()) {
            return original.call(encoder, name, colorView, clearColor, depthView, clearDepth);
        }

        Minecraft mc = Minecraft.getInstance();
        boolean hasBlurMod = RenderOptConfig.hasBlurModSafe();
        boolean hasOpenScreen = hasBlurMod
                && mc != null
                && mc.gui != null
                && (mc.gui.screen() != null || mc.gui.overlay() != null);
        boolean hasPanorama = mc != null
                && mc.gameRenderer != null
                && mc.gameRenderer.gameRenderState() != null
                && mc.gameRenderer.gameRenderState().guiRenderState != null
                && mc.gameRenderer.gameRenderState().guiRenderState.panoramaRenderState != null;
        RenderOptGuiDepthState state = RenderOptGuiDepthState.getInstance();
        long nowNanos = (!hasPanorama && state.needsBlurTimestamp(hasBlurMod, hasOpenScreen))
                ? System.nanoTime()
                : 0L;
        boolean eligible = state.canElideGuiDepthWithGrace(
                true,
                hasBlurMod,
                hasOpenScreen,
                hasPanorama,
                nowNanos);
        if (eligible && !state.currentGuiRangeNeedsDepth()) {
            // Preserve depth attachment (without clear) when doing so allows VulkanCommandEncoder's
            // RenderPassCoalescer to merge this 2D GUI pass directly into a suspended TBDR pass
            // with zero tile-SRAM flush/reload (Mode 2 & Standalone; cleanly null/false in Mode 1).
            VulkanCommandEncoderVk2Access encAccess = VulkanEncoderResolver.unwrap(encoder);
            if (encAccess != null && encAccess.vk2$canMergeWithSuspendedPass(colorView, depthView)) {
                return original.call(encoder, name, colorView, clearColor, depthView, OptionalDouble.empty());
            }
            return original.call(encoder, name, colorView, clearColor, null, OptionalDouble.empty());
        }

        GpuTexture targetDepthTex = depthView.texture();
        OptionalDouble effectiveClear = state.consumeGuiClearDepthIfDeferred(targetDepthTex, clearDepth);
        return original.call(encoder, name, colorView, clearColor, depthView, effectiveClear);
    }
}
