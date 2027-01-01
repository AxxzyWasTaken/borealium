package org.aurora.borealium.mixin.renderopt;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.frontend.FrontendCommandEncoder;
import org.aurora.borealium.renderopt.GnetumSparseCompositeController;
import org.joml.Vector4fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.nio.ByteBuffer;

/**
 * Backend-agnostic {@link FrontendCommandEncoder} lifecycle hooks for Wave 9B-2 (Gnetum sparse HUD
 * compositing). Gated by {@code BorealiumMixinPlugin} to apply only when {@code gnetum} is loaded.
 */
@Mixin(value = FrontendCommandEncoder.class, remap = false)
public abstract class GnetumCommandEncoderMixin {

    @Inject(
            method = "clearColorTexture(Lcom/mojang/renderpearl/api/textures/GpuTexture;Lorg/joml/Vector4fc;)V",
            at = @At("HEAD"),
            require = 0)
    private void renderopt$gnetumOnClearColor(GpuTexture texture, Vector4fc color, CallbackInfo ci) {
        GnetumSparseCompositeController.onClearColor(texture, color);
    }

    @Inject(
            method = "clearColorAndDepthTextures(Lcom/mojang/renderpearl/api/textures/GpuTexture;Lorg/joml/Vector4fc;Lcom/mojang/renderpearl/api/textures/GpuTexture;D)V",
            at = @At("HEAD"),
            require = 0)
    private void renderopt$gnetumOnClearColorAndDepth(
            GpuTexture colorTexture,
            Vector4fc color,
            GpuTexture depthTexture,
            double depth,
            CallbackInfo ci) {
        GnetumSparseCompositeController.onClearColor(colorTexture, color);
    }

    @Inject(
            method = "clearColorAndDepthTextures(Lcom/mojang/renderpearl/api/textures/GpuTexture;Lorg/joml/Vector4fc;Lcom/mojang/renderpearl/api/textures/GpuTexture;DIIIII)V",
            at = @At("HEAD"),
            require = 0)
    private void renderopt$gnetumOnClearColorAndDepthRegion(
            GpuTexture colorTexture,
            Vector4fc color,
            GpuTexture depthTexture,
            double depth,
            int x,
            int y,
            int width,
            int height,
            int mipLevel,
            CallbackInfo ci) {
        GnetumSparseCompositeController.onTextureDirectWrite(colorTexture);
    }

    @Inject(
            method = "createRenderPass(Lcom/mojang/renderpearl/api/commands/RenderPassDescriptor;)Lcom/mojang/renderpearl/api/commands/RenderPass;",
            at = @At("HEAD"),
            require = 0)
    private void renderopt$gnetumOnCreateRenderPass(
            RenderPassDescriptor descriptor,
            CallbackInfoReturnable<RenderPass> cir) {
        GnetumSparseCompositeController.onCreateRenderPass(descriptor);
    }

    @Inject(
            method = "copyTextureToTexture(Lcom/mojang/renderpearl/api/textures/GpuTexture;Lcom/mojang/renderpearl/api/textures/GpuTexture;IIIIIII)V",
            at = @At("HEAD"),
            require = 0)
    private void renderopt$gnetumOnCopyTexture(
            GpuTexture source,
            GpuTexture destination,
            int mipLevel,
            int dstX,
            int dstY,
            int srcX,
            int srcY,
            int width,
            int height,
            CallbackInfo ci) {
        GnetumSparseCompositeController.onTextureDirectWrite(destination);
    }

    @Inject(
            method = "writeToTexture(Lcom/mojang/renderpearl/api/textures/GpuTexture;Lcom/mojang/blaze3d/platform/NativeImage;)V",
            at = @At("HEAD"),
            require = 0)
    private void renderopt$gnetumOnWriteNativeImage(GpuTexture destination, NativeImage image, CallbackInfo ci) {
        GnetumSparseCompositeController.onTextureDirectWrite(destination);
    }

    @Inject(
            method = "writeToTexture(Lcom/mojang/renderpearl/api/textures/GpuTexture;Lcom/mojang/blaze3d/platform/NativeImage;IIII)V",
            at = @At("HEAD"),
            require = 0)
    private void renderopt$gnetumOnWriteNativeImageRegion(
            GpuTexture destination,
            NativeImage image,
            int mipLevel,
            int x,
            int y,
            int layer,
            CallbackInfo ci) {
        GnetumSparseCompositeController.onTextureDirectWrite(destination);
    }

    @Inject(
            method = "writeToTexture(Lcom/mojang/renderpearl/api/textures/GpuTexture;Ljava/nio/ByteBuffer;IIIIII)V",
            at = @At("HEAD"),
            require = 0)
    private void renderopt$gnetumOnWriteByteBuffer(
            GpuTexture destination,
            ByteBuffer source,
            int mipLevel,
            int x,
            int y,
            int width,
            int height,
            int layer,
            CallbackInfo ci) {
        GnetumSparseCompositeController.onTextureDirectWrite(destination);
    }

    @Inject(
            method = "copyBufferToTexture(Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;IIIILcom/mojang/renderpearl/api/textures/GpuTexture;IIIIII)V",
            at = @At("HEAD"),
            require = 0)
    private void renderopt$gnetumOnCopyBufferToTexture(
            GpuBufferSlice source,
            int offset,
            int stride,
            int rowLength,
            int imageHeight,
            GpuTexture destination,
            int mipLevel,
            int x,
            int y,
            int width,
            int height,
            int layer,
            CallbackInfo ci) {
        GnetumSparseCompositeController.onTextureDirectWrite(destination);
    }
}
