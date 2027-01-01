package org.aurora.borealium.mixin.particles;

import net.minecraft.client.Camera;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.util.ARGB;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import org.aurora.borealium.particles.InstancedParticleBuckets;
import org.aurora.borealium.particles.InstancedParticlePipelines;
import org.aurora.borealium.particles.InstancedQuadParticleStateAccess;
import org.aurora.borealium.particles.OverflowParticlesCompat;
import org.aurora.borealium.particles.ParticleSubClassGuard;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Fast GPU-instanced extraction path for standard billboard {@link SingleQuadParticle} instances.
 *
 * <p>Priority {@code 1100} ensures companion particle-culling mods (such as {@code particle_core}
 * at default priority {@code 1000}) can cancel culled particles first, while Borealium's fallback
 * scratch-quaternion mixin ({@code p2uma.SingleQuadParticleMixin} at priority {@code 1200}) handles
 * any custom/modded particle subclasses that fall through.</p>
 */
@Mixin(value = SingleQuadParticle.class, priority = 1100)
public abstract class SingleQuadParticleInstancedMixin extends Particle {
    @Shadow
    protected float rCol;

    @Shadow
    protected float gCol;

    @Shadow
    protected float bCol;

    @Shadow
    protected float alpha;

    @Shadow
    protected float roll;

    @Shadow
    protected float oRoll;

    @Shadow
    protected TextureAtlasSprite sprite;

    protected SingleQuadParticleInstancedMixin() {
        super(null, 0.0, 0.0, 0.0);
    }

    @Shadow
    public abstract SingleQuadParticle.FacingCameraMode getFacingCameraMode();

    @Shadow
    public abstract float getQuadSize(float partialTick);

    @Shadow
    protected abstract float getU0();

    @Shadow
    protected abstract float getU1();

    @Shadow
    protected abstract float getV0();

    @Shadow
    protected abstract float getV1();

    @Shadow
    protected abstract SingleQuadParticle.Layer getLayer();

    @Inject(
            method = "extract(Lnet/minecraft/client/renderer/state/level/QuadParticleRenderState;Lnet/minecraft/client/Camera;F)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void borealium$extractInstanced(
            QuadParticleRenderState state,
            Camera camera,
            float partialTick,
            CallbackInfo ci
    ) {
        if (!InstancedParticlePipelines.isExtractionEnabled()) {
            return;
        }
        // Only intercept the exact base QuadParticleRenderState class; wrapper subclasses such as
        // overflowparticles' BlendingRenderState (custom blendMode != 0) and ParticlePreview$Collector
        // must fall through to vanilla extractRotatedQuad so they submit into their own state.
        if (state == null || state.getClass() != QuadParticleRenderState.class) {
            return;
        }
        if (!(state instanceof InstancedQuadParticleStateAccess access)) {
            return;
        }
        if (!ParticleSubClassGuard.isStandardQuadSubclass(this.getClass())) {
            return;
        }
        int facingMode = ParticleSubClassGuard.classifyFacingMode(this.getFacingCameraMode());
        if (facingMode < 0) {
            return;
        }
        SingleQuadParticle.Layer layer = this.getLayer();
        if (!ParticleSubClassGuard.isStandardParticleLayer(layer)) {
            return;
        }

        float size = this.getQuadSize(partialTick);
        boolean overflowParticlesActive = OverflowParticlesCompat.isActive();
        if (overflowParticlesActive) {
            float opScale = OverflowParticlesCompat.sizeScaleOrNaNIfFallback(this);
            if (!Float.isFinite(opScale)) {
                return;
            }
            size *= opScale;
        }
        // Preserve vanilla's exact `if (this.roll != 0.0F)` guard.
        float rollRadians = (this.roll != 0.0F) ? Mth.lerp(partialTick, this.oRoll, this.roll) : 0.0F;
        if (!Float.isFinite(size) || !Float.isFinite(rollRadians)) {
            return;
        }

        Vec3 camPos = camera.position();
        float relX = (float) (Mth.lerp(partialTick, this.xo, this.x) - camPos.x());
        float relY = (float) (Mth.lerp(partialTick, this.yo, this.y) - camPos.y());
        float relZ = (float) (Mth.lerp(partialTick, this.zo, this.z) - camPos.z());

        int argb = ARGB.colorFromFloat(this.alpha, this.rCol, this.gCol, this.bCol);
        int packedLight = this.getLightCoords(partialTick);
        if (overflowParticlesActive) {
            packedLight = OverflowParticlesCompat.adjustPackedLight(packedLight);
        }

        boolean accepted = access.borealium$instancedBuckets().tryAdd(
                layer,
                camera.rotation(),
                relX,
                relY,
                relZ,
                size,
                this.getU0(),
                this.getU1(),
                this.getV0(),
                this.getV1(),
                argb,
                packedLight,
                facingMode,
                rollRadians
        );
        if (!accepted) {
            return;
        }
        // Keep animated block/item debris sprites alive under Sodium's animateOnlyVisibleTextures.
        InstancedParticleBuckets.markSpriteActive(this.sprite);
        ci.cancel();
    }
}
