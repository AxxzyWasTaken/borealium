package org.aurora.borealium.mixin.particles;

import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import org.aurora.borealium.particles.InstancedParticleBuckets;
import org.aurora.borealium.particles.InstancedParticlePipelines;
import org.aurora.borealium.particles.InstancedQuadParticleStateAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Attaches compact 40-byte GPU-instanced particle buckets to {@link QuadParticleRenderState},
 * preserves exact vanilla insertion order when a translucent layer mixes fallback and instanced
 * particles, drains sparse (&lt; {@link InstancedParticleBuckets#MIN_INSTANCED_PARTICLES}) frames
 * into vanilla to avoid extra ring-buffer/pipeline overhead, and ensures instanced-only frames
 * still submit cleanly to {@link SubmitNodeCollector}.
 */
@Mixin(QuadParticleRenderState.class)
public abstract class QuadParticleRenderStateInstancedMixin implements InstancedQuadParticleStateAccess {
    @Shadow
    private int particleCount;

    @Unique
    private InstancedParticleBuckets borealium$instancedBuckets;

    @Override
    public InstancedParticleBuckets borealium$instancedBuckets() {
        InstancedParticleBuckets b = this.borealium$instancedBuckets;
        if (b == null) {
            b = new InstancedParticleBuckets();
            this.borealium$instancedBuckets = b;
        }
        return b;
    }

    @Override
    public boolean borealium$hasInstancedParticles() {
        InstancedParticleBuckets b = this.borealium$instancedBuckets;
        return b != null && !b.isEmpty();
    }

    @Inject(
            method = "add(Lnet/minecraft/client/particle/SingleQuadParticle$Layer;FFFFFFFFFFFFII)V",
            at = @At("HEAD")
    )
    private void borealium$preserveTranslucentFallbackOrder(
            SingleQuadParticle.Layer layer,
            float x, float y, float z,
            float qx, float qy, float qz, float qw,
            float size,
            float u0, float u1, float v0, float v1,
            int color,
            int lightCoords,
            CallbackInfo ci
    ) {
        if (layer == null || !layer.translucent()) {
            return;
        }
        InstancedParticleBuckets b = this.borealium$instancedBuckets;
        if (b == null && !InstancedParticlePipelines.isExtractionEnabled()) {
            return;
        }
        if (b == null) {
            b = this.borealium$instancedBuckets();
        }
        b.onVanillaFallbackAdd(layer, (QuadParticleRenderState) (Object) this);
    }

    @Inject(method = "isEmpty()Z", at = @At("RETURN"), cancellable = true)
    private void borealium$includeInstancedInIsEmpty(CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ() && this.borealium$hasInstancedParticles()) {
            cir.setReturnValue(false);
        }
    }

    @Inject(method = "clear()V", at = @At("TAIL"))
    private void borealium$clearInstancedBuckets(CallbackInfo ci) {
        InstancedParticleBuckets b = this.borealium$instancedBuckets;
        if (b != null) {
            b.clear();
        }
    }

    @Inject(
            method = "submit(Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V",
            at = @At("HEAD")
    )
    private void borealium$drainSparseInstancedFrameToVanilla(
            SubmitNodeCollector collector,
            CameraRenderState cameraRenderState,
            CallbackInfo ci
    ) {
        InstancedParticleBuckets b = this.borealium$instancedBuckets;
        if (b != null && !b.isEmpty()) {
            b.drainToStateIfBelowThreshold((QuadParticleRenderState) (Object) this);
        }
    }

    @Inject(
            method = "submit(Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V",
            at = @At("TAIL")
    )
    private void borealium$submitWhenOnlyInstanced(
            SubmitNodeCollector collector,
            CameraRenderState cameraRenderState,
            CallbackInfo ci
    ) {
        // Vanilla submit() checks `this.particleCount > 0` directly without calling isEmpty().
        if (this.particleCount <= 0 && this.borealium$hasInstancedParticles()) {
            collector.submitQuadParticleGroup((QuadParticleRenderState) (Object) this);
        }
    }
}
