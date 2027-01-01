package org.aurora.borealium.mixin.renderopt;

import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.ParticleGroupRenderState;
import net.minecraft.client.renderer.state.level.ParticlesRenderState;
import org.aurora.borealium.renderopt.EmptyWorldPassSkips;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/**
 * Visually-lossless early-out on {@link ParticlesRenderState#submit} when zero particle groups
 * (or only empty quad-particle groups) are queued for submission. Leaves
 * {@link ParticlesRenderState#reset()} untouched so per-frame cleanup always runs.
 */
@Mixin(value = ParticlesRenderState.class, remap = false)
public abstract class ParticlesRenderStateSkipMixin {

    @Shadow
    @Final
    public List<ParticleGroupRenderState> particles;

    @Inject(
            method = "submit(Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 0)
    private void renderopt$skipEmptyParticlesSubmit(
            SubmitNodeCollector collector,
            CameraRenderState cameraRenderState,
            CallbackInfo ci) {
        if (EmptyWorldPassSkips.shouldSkipParticleSubmit(this.particles)) {
            ci.cancel();
        }
    }
}
