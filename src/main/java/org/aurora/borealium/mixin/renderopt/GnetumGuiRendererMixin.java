package org.aurora.borealium.mixin.renderopt;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import net.minecraft.client.gui.render.GuiRenderer;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import org.aurora.borealium.renderopt.GnetumSparseCompositeController;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.Supplier;

/**
 * {@link GuiRenderer} integration for Wave 9B-2 (Gnetum sparse / occupied-tile HUD compositing).
 *
 * <p>Gated by {@code BorealiumMixinPlugin} to apply only when {@code gnetum} is loaded, and works
 * identically across Polydium Mode 1, Mode 2, and Standalone Sodium.</p>
 */
@Mixin(value = GuiRenderer.class, remap = false, priority = 1050)
public abstract class GnetumGuiRendererMixin {

    @Inject(method = "render", at = @At("HEAD"), require = 0)
    private void renderopt$gnetumBeginGuiRender(CallbackInfo ci) {
        GnetumSparseCompositeController.beginGuiRenderFromMinecraft();
    }

    @Inject(method = "render", at = @At("RETURN"), require = 0)
    private void renderopt$gnetumEndGuiRender(CallbackInfo ci) {
        GnetumSparseCompositeController.endGuiRender();
    }

    @Inject(
            method = "draw",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/GameRenderer;processBlurEffect()V"),
            require = 0)
    private void renderopt$gnetumOnBlur(CallbackInfo ci) {
        GnetumSparseCompositeController.onGuiBlur();
    }

    @Inject(method = "executeDrawRange", at = @At("HEAD"), require = 0)
    private void renderopt$gnetumBeginExecuteDrawRange(
            Supplier<String> name,
            RenderTarget target,
            GpuBufferSlice dynamicTransforms,
            int from,
            int to,
            CallbackInfo ci) {
        GnetumSparseCompositeController.beginGuiExecuteDrawRange(target);
    }

    @Inject(method = "executeDrawRange", at = @At("RETURN"), require = 0)
    private void renderopt$gnetumEndExecuteDrawRange(
            Supplier<String> name,
            RenderTarget target,
            GpuBufferSlice dynamicTransforms,
            int from,
            int to,
            CallbackInfo ci) {
        GnetumSparseCompositeController.endGuiExecuteDrawRange();
    }

    @ModifyVariable(method = "addElementToMesh", at = @At("HEAD"), argsOnly = true, require = 0)
    private GuiElementRenderState renderopt$gnetumRewriteComposite(GuiElementRenderState state) {
        return GnetumSparseCompositeController.rewriteCompositeElement(state);
    }

    @WrapOperation(
            method = "addElementToMesh",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/state/gui/GuiElementRenderState;buildVertices(Lcom/mojang/blaze3d/vertex/VertexConsumer;)V"),
            require = 0)
    private void renderopt$gnetumTrackElementVertices(
            GuiElementRenderState state,
            VertexConsumer consumer,
            Operation<Void> original) {
        if (!GnetumSparseCompositeController.isTrackingActive()) {
            original.call(state, consumer);
            return;
        }
        VertexConsumer tracked = GnetumSparseCompositeController.beginTrackingElement(consumer, state);
        try {
            original.call(state, tracked);
        } finally {
            GnetumSparseCompositeController.endTrackingElement();
        }
    }
}
