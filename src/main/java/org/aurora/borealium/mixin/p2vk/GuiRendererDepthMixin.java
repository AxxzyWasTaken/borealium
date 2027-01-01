package org.aurora.borealium.mixin.p2vk;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.client.gui.render.GuiRenderer;
import org.aurora.borealium.vk2.GuiDepthElisionHelper;
import org.aurora.borealium.vk2.VulkanCommandEncoderVk2Access;
import org.aurora.borealium.vk2.VulkanEncoderResolver;
import org.aurora.borealium.vk2.VulkanFastPathConfig;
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
 * Eliminates the dead post-blur depth clear and unused {@code MainTarget} depth
 * attachment during 2D GUI rendering whenever no queued GUI draw in the active
 * range uses depth testing/writing ({@code pipeline.wantsDepthTexture() == false}).
 *
 * <p>Automatically falls back to attaching depth with a lazy {@code LOAD_OP_CLEAR}
 * (preserving exact Reversed-Z {@code 0.0}) if any modded GUI pipeline requests depth,
 * and marks attached GUI depth ephemeral ({@code STORE_OP_DONT_CARE}) so TBDR never
 * writes GUI depth back to RAM.
 */
@Mixin(value = GuiRenderer.class, remap = false)
public abstract class GuiRendererDepthMixin {
    @Shadow
    @Final
    private List<?> draws;

    @Shadow
    private int firstDrawIndexAfterBlur;

    @Unique
    private RenderTarget vk2$curRenderTarget;

    @Unique
    private int vk2$curStart;

    @Unique
    private int vk2$curEnd;

    @Unique
    private boolean vk2$rangeNeedsDepth(int start, int end) {
        return GuiDepthElisionHelper.anyVk2DrawNeedsDepth(this.draws, start, end);
    }

    @WrapOperation(
            method = "draw",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;clearDepthTexture(Lcom/mojang/renderpearl/api/textures/GpuTexture;D)V"
            ),
            require = 0
    )
    private void borealium$deferPostBlurGuiDepthClear(
            CommandEncoder encoder,
            GpuTexture depthTexture,
            double clearDepth,
            Operation<Void> original) {
        VulkanCommandEncoderVk2Access encAccess = VulkanEncoderResolver.unwrap(encoder);
        if (encAccess != null
                && encAccess.vk2$hasDynamicRendering()
                && GuiDepthElisionHelper.canElideGuiDepthCurrentFrame(false)
                && !vk2$rangeNeedsDepth(this.firstDrawIndexAfterBlur, this.draws.size())) {
            GuiDepthElisionHelper.markPreGuiDepthClearDeferred(depthTexture, clearDepth);
            return;
        }
        original.call(encoder, depthTexture, clearDepth);
    }

    @Inject(method = "executeDrawRange", at = @At("HEAD"), require = 0)
    private void borealium$captureDrawRangeContext(
            Supplier<String> label,
            RenderTarget renderTarget,
            GpuBufferSlice transforms,
            int start,
            int end,
            CallbackInfo ci) {
        this.vk2$curRenderTarget = renderTarget;
        this.vk2$curStart = start;
        this.vk2$curEnd = end;
    }

    @Inject(method = "executeDrawRange", at = @At("RETURN"), require = 0)
    private void borealium$clearDrawRangeContext(
            Supplier<String> label,
            RenderTarget renderTarget,
            GpuBufferSlice transforms,
            int start,
            int end,
            CallbackInfo ci) {
        this.vk2$curRenderTarget = null;
    }

    @WrapOperation(
            method = "executeDrawRange",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;createRenderPass(Ljava/util/function/Supplier;Lcom/mojang/renderpearl/api/textures/GpuTextureView;Ljava/util/Optional;Lcom/mojang/renderpearl/api/textures/GpuTextureView;Ljava/util/OptionalDouble;)Lcom/mojang/renderpearl/api/commands/RenderPass;"
            ),
            require = 0
    )
    private RenderPass borealium$elideUnusedGuiDepthAttachment(
            CommandEncoder encoder,
            Supplier<String> passLabel,
            GpuTextureView colorView,
            Optional<Vector4fc> colorClear,
            GpuTextureView depthView,
            OptionalDouble depthClear,
            Operation<RenderPass> original) {
        if (depthView == null) {
            return original.call(encoder, passLabel, colorView, colorClear, null, depthClear);
        }

        VulkanCommandEncoderVk2Access encAccess = VulkanEncoderResolver.unwrap(encoder);
        boolean hasDyn = encAccess != null && encAccess.vk2$hasDynamicRendering();
        if (!hasDyn
                || GuiDepthElisionHelper.isBlurModBlockingCurrentFrame()
                || GuiDepthElisionHelper.hasPanoramaSafe()) {
            return original.call(encoder, passLabel, colorView, colorClear, depthView, depthClear);
        }

        boolean needsDepth = vk2$rangeNeedsDepth(this.vk2$curStart, this.vk2$curEnd);
        if (!needsDepth && VulkanFastPathConfig.isGuiDepthElisionEnabled()) {
            // If a world/hand render pass on the exact same (colorView, depthView) is currently
            // suspended and ready to coalesce, keeping depthView attached WITHOUT clearing it
            // lets the 2D GUI render directly into the still-open TBDR tile pass (zero tile
            // flush + reload of the 30.9 MB Retina color buffer!). Otherwise, strip depthView.
            if (encAccess.vk2$canMergeWithSuspendedPass(colorView, depthView)) {
                return original.call(encoder, passLabel, colorView, colorClear, depthView, OptionalDouble.empty());
            }
            if (VulkanFastPathConfig.statsEnabled) {
                VulkanFastPathConfig.STAT_GUI_DEPTH_ATTACHMENTS_ELIDED.incrementAndGet();
            }
            return original.call(encoder, passLabel, colorView, colorClear, null, OptionalDouble.empty());
        }

        // Fallback path: a modded GUI pipeline needs depth -> lazily fuse deferred clear if any
        OptionalDouble effectiveDepthClear = depthClear;
        if ((effectiveDepthClear == null || effectiveDepthClear.isEmpty()) && this.vk2$curRenderTarget != null) {
            OptionalDouble lazy = GuiDepthElisionHelper.consumeDeferredPreGuiDepthClear(
                    this.vk2$curRenderTarget.getDepthTexture());
            if (lazy.isPresent()) {
                effectiveDepthClear = lazy;
            }
        }

        boolean canDiscardGuiDepth = VulkanFastPathConfig.isEphemeralDepthStoreDontCareEnabled()
                && (this.vk2$curEnd >= this.draws.size() || this.vk2$curEnd <= this.firstDrawIndexAfterBlur);
        if (canDiscardGuiDepth) {
            encAccess.vk2$hintNextPassDepthStoreDontCare();
            try {
                return original.call(encoder, passLabel, colorView, colorClear, depthView, effectiveDepthClear);
            } finally {
                encAccess.vk2$clearDepthOpOverrides();
            }
        }
        return original.call(encoder, passLabel, colorView, colorClear, depthView, effectiveDepthClear);
    }
}
