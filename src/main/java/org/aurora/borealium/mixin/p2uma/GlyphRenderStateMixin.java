package org.aurora.borealium.mixin.p2uma;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.font.TextRenderable;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.state.gui.GlyphRenderState;
import org.aurora.borealium.uma2.GlyphRenderCache;
import org.aurora.borealium.uma2.UmaHardwareGate;
import org.joml.Matrix3x2fc;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Eliminates per-glyph {@link Matrix4f} and {@link TextureSetup} allocation churn in
 * {@link GlyphRenderState}, remaining 100% compatible with ImmediatelyFast and dynamic GUI elements.
 */
@Mixin(GlyphRenderState.class)
public abstract class GlyphRenderStateMixin {
    @Shadow
    @Final
    private Matrix3x2fc pose;

    @Shadow
    @Final
    private TextRenderable renderable;

    @Inject(method = "buildVertices(Lcom/mojang/blaze3d/vertex/VertexConsumer;)V", at = @At("HEAD"), cancellable = true)
    private void borealium$buildGlyphVerticesWithScratchMatrix(VertexConsumer consumer, CallbackInfo ci) {
        if (!UmaHardwareGate.isPhase2UmaActive()
                || !GlyphRenderCache.isSafeScratchRenderable(this.renderable)) {
            return;
        }
        GlyphRenderCache cache = GlyphRenderCache.currentThreadCache();
        Matrix4f mat = cache.tryAcquireScratchIdentityMatrix();
        if (mat == null) {
            return;
        }
        try {
            mat.mul(this.pose);
            this.renderable.render(mat, consumer, 15728880, true);
        } finally {
            cache.releaseScratchMatrix();
        }
        ci.cancel();
    }

    @Inject(method = "textureSetup()Lnet/minecraft/client/gui/render/TextureSetup;", at = @At("HEAD"), cancellable = true)
    private void borealium$cachedGlyphTextureSetup(CallbackInfoReturnable<TextureSetup> cir) {
        if (!UmaHardwareGate.isPhase2UmaActive()) {
            return;
        }
        GpuTextureView view = this.renderable.textureView();
        GpuSampler nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        GpuTextureView lightmap = Minecraft.getInstance().gameRenderer.lightmap();
        GpuSampler linear = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
        cir.setReturnValue(
                GlyphRenderCache.currentThreadCache()
                        .getOrCreateSingleTextureWithLightmap(view, nearest, lightmap, linear)
        );
    }
}
