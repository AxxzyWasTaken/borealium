package org.aurora.borealium.particles;

/**
 * Duck interface implemented by {@code QuadParticleRenderState} via
 * {@code QuadParticleRenderStateInstancedMixin}. Lives outside {@code org.aurora.borealium.mixin.*}
 * to satisfy Sponge Mixin classloading hygiene.
 */
public interface InstancedQuadParticleStateAccess {
    InstancedParticleBuckets borealium$instancedBuckets();

    boolean borealium$hasInstancedParticles();
}
