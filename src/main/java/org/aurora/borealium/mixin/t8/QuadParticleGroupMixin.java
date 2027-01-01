package org.aurora.borealium.mixin.t8;

import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.client.Camera;
import net.minecraft.client.particle.QuadParticleGroup;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.state.level.ParticleGroupRenderState;
import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.world.ParticleLodGovernor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Hooks {@link QuadParticleGroup#extractRenderState} instead of {@link SingleQuadParticle}
 * so Sodium's fast particle extractor remains enabled while distant/sub-pixel ambient particles
 * are culled with hoisted camera/FOV parameters, zero-boxing {@code @Redirect}, and batched
 * metrics updates.
 */
@Mixin(QuadParticleGroup.class)
public abstract class QuadParticleGroupMixin {

    @Unique
    private boolean borealium$lodActive;

    @Unique
    private double borealium$camX;

    @Unique
    private double borealium$camY;

    @Unique
    private double borealium$camZ;

    @Unique
    private float borealium$fov;

    @Unique
    private double borealium$projScaleSq;

    @Unique
    private int borealium$culledInGroup;

    @Unique
    private boolean borealium$recordMetrics;

    @Inject(method = "extractRenderState", at = @At("HEAD"))
    private void borealium$beginParticleGroup(
            Frustum frustum,
            Camera camera,
            float partialTick,
            CallbackInfoReturnable<ParticleGroupRenderState> cir) {
        int bits = BorealiumServices.featureBits;
        boolean active = (bits & BorealiumServices.BIT_ENTITY_PARTICLE_OPT) != 0 && camera != null;
        this.borealium$lodActive = active;
        this.borealium$culledInGroup = 0;
        if (!active) {
            this.borealium$recordMetrics = false;
            return;
        }
        this.borealium$recordMetrics = (bits & BorealiumServices.BIT_F3_TELEMETRY) != 0;
        ParticleLodGovernor.ensureInitialized();
        var camPos = camera.position();
        this.borealium$camX = camPos.x;
        this.borealium$camY = camPos.y;
        this.borealium$camZ = camPos.z;
        float fov = camera.getFov();
        this.borealium$fov = fov;
        this.borealium$projScaleSq = ParticleLodGovernor.projectionScaleSq(
                fov, ParticleLodGovernor.resolveScreenHeightPx());
    }

    @Redirect(
            method = "extractRenderState",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/culling/Frustum;pointInFrustum(DDD)Z"
            ),
            require = 0)
    private boolean borealium$cullDistantParticle(
            Frustum frustum,
            double px,
            double py,
            double pz,
            @Local SingleQuadParticle particle,
            @Local(argsOnly = true) float partialTick) {
        return frustum.pointInFrustum(px, py, pz)
                && this.borealium$keepParticle(particle, partialTick, px, py, pz);
    }

    @Unique
    private boolean borealium$keepParticle(
            SingleQuadParticle particle,
            float partialTick,
            double px,
            double py,
            double pz) {
        return !this.borealium$lodActive || this.borealium$keepParticleSlow(particle, partialTick, px, py, pz);
    }

    @Unique
    private boolean borealium$keepParticleSlow(
            SingleQuadParticle particle,
            float partialTick,
            double px,
            double py,
            double pz) {
        boolean cull = ParticleLodGovernor.shouldCullSingleQuadParticleHoisted(
                particle,
                particle.getQuadSize(partialTick),
                px,
                py,
                pz,
                this.borealium$camX,
                this.borealium$camY,
                this.borealium$camZ,
                this.borealium$fov,
                this.borealium$projScaleSq);
        if (cull) {
            this.borealium$culledInGroup++;
        }
        return !cull;
    }

    @Inject(method = "extractRenderState", at = @At("RETURN"))
    private void borealium$endParticleGroup(
            Frustum frustum,
            Camera camera,
            float partialTick,
            CallbackInfoReturnable<ParticleGroupRenderState> cir) {
        int culled = this.borealium$culledInGroup;
        if (culled > 0) {
            if (this.borealium$recordMetrics) {
                BorealiumMetrics.INSTANCE.particlesCulled.addAndGet(culled);
            }
            this.borealium$culledInGroup = 0;
        }
        this.borealium$recordMetrics = false;
        this.borealium$lodActive = false;
    }
}
