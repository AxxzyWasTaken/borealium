package org.aurora.borealium.mixin.p2uma;

import net.minecraft.client.Camera;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import net.minecraft.util.Mth;
import org.aurora.borealium.uma2.UmaHardwareGate;
import org.joml.Quaternionf;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Eliminates per-particle {@code new Quaternionf()} heap allocation inside
 * {@link SingleQuadParticle#extract(QuadParticleRenderState, Camera, float)} using a reusable
 * thread-local scratch quaternion.
 */
@Mixin(value = SingleQuadParticle.class, priority = 1200)
public abstract class SingleQuadParticleMixin {
    @Unique
    private static final ThreadLocal<Quaternionf> BOREALIUM_SCRATCH_QUAT = ThreadLocal.withInitial(Quaternionf::new);

    @Shadow
    protected float roll;

    @Shadow
    protected float oRoll;

    @Shadow
    public abstract SingleQuadParticle.FacingCameraMode getFacingCameraMode();

    @Shadow
    protected abstract void extractRotatedQuad(QuadParticleRenderState state, Camera camera, Quaternionf rotation, float partialTick);

    @Inject(
            method = "extract(Lnet/minecraft/client/renderer/state/level/QuadParticleRenderState;Lnet/minecraft/client/Camera;F)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void borealium$extractWithScratchQuaternion(
            QuadParticleRenderState state,
            Camera camera,
            float partialTick,
            CallbackInfo ci
    ) {
        if (!UmaHardwareGate.isPhase2UmaActive()) {
            return;
        }
        Quaternionf scratch = BOREALIUM_SCRATCH_QUAT.get().identity();
        this.getFacingCameraMode().setRotation(scratch, camera, partialTick);
        if (this.roll != 0.0F) {
            scratch.rotateZ(Mth.lerp(partialTick, this.oRoll, this.roll));
        }
        this.extractRotatedQuad(state, camera, scratch, partialTick);
        ci.cancel();
    }
}
