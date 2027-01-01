package org.aurora.borealium.mixin.renderopt;

import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.QuadParticleFeatureRenderer;
import org.aurora.borealium.renderopt.EmptyWorldPassSkips;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/**
 * Skips {@link QuadParticleFeatureRenderer#finishPrepare(FeatureFrameContext)}'s unconditional
 * {@code Matrix4f} copy and {@code DynamicUniforms.writeTransform(...)} GPU staging write on
 * frames where zero particle groups were prepared ({@code groups.isEmpty()}).
 */
@Mixin(value = QuadParticleFeatureRenderer.class, remap = false)
public abstract class QuadParticleFeatureRendererEmptySkipMixin {

    @Shadow
    @Final
    private List<?> groups;

    @Inject(
            method = "finishPrepare(Lnet/minecraft/client/renderer/feature/FeatureFrameContext;)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 0)
    private void renderopt$skipEmptyParticleFinishPrepare(
            FeatureFrameContext ctx,
            CallbackInfo ci) {
        if (EmptyWorldPassSkips.shouldSkipEmptyParticlePrepare(this.groups)) {
            ci.cancel();
        }
    }
}
