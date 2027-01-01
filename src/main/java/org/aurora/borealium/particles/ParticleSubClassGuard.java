package org.aurora.borealium.particles;

import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import net.minecraft.client.Camera;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import org.joml.Quaternionf;

import java.lang.reflect.Method;

/**
 * Fast, cached safety guard deciding whether a {@link SingleQuadParticle} subclass and runtime
 * state are eligible for the GPU-instanced billboard fast path.
 *
 * <p>Any vanilla or modded particle subclass that overrides {@code extract} or either
 * {@code extractRotatedQuad} overload (for example, world-aligned particles like
 * {@code ShriekParticle} or custom modded renderers), uses a custom {@link SingleQuadParticle.FacingCameraMode},
 * or renders with a custom {@link RenderPipeline} / {@link SingleQuadParticle.Layer} automatically
 * returns {@code false} and falls back seamlessly to the vanilla {@code VertexConsumer} path.</p>
 */
public final class ParticleSubClassGuard {
    private static final ClassValue<Boolean> SAFE_SUBCLASS_CACHE = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            return inspectSubclass(type);
        }
    };

    private ParticleSubClassGuard() {}

    /**
     * Returns {@code true} iff {@code particleClass} inherits {@link SingleQuadParticle}'s
     * standard {@code extract} and {@code extractRotatedQuad} implementations unmodified.
     */
    public static boolean isStandardQuadSubclass(Class<?> particleClass) {
        if (particleClass == null || !SingleQuadParticle.class.isAssignableFrom(particleClass)) {
            return false;
        }
        return SAFE_SUBCLASS_CACHE.get(particleClass);
    }

    /**
     * Classifies {@code mode} into {@link InstancedParticleFormat#FACING_LOOKAT_XYZ},
     * {@link InstancedParticleFormat#FACING_LOOKAT_Y}, or {@code -1} if custom/unsupported.
     */
    public static int classifyFacingMode(SingleQuadParticle.FacingCameraMode mode) {
        if (mode == SingleQuadParticle.FacingCameraMode.LOOKAT_XYZ) {
            return InstancedParticleFormat.FACING_LOOKAT_XYZ;
        }
        if (mode == SingleQuadParticle.FacingCameraMode.LOOKAT_Y) {
            return InstancedParticleFormat.FACING_LOOKAT_Y;
        }
        return -1;
    }

    /**
     * Returns {@code true} iff {@code layer} uses vanilla's standard particle render pipelines
     * (and standard OIT particle pipeline set when translucent and OIT is configured).
     */
    public static boolean isStandardParticleLayer(SingleQuadParticle.Layer layer) {
        if (layer == null) {
            return false;
        }
        RenderPipeline pipeline = layer.pipeline();
        if (!layer.translucent()) {
            return pipeline == RenderPipelines.OPAQUE_PARTICLE;
        }
        if (pipeline != RenderPipelines.TRANSLUCENT_PARTICLE) {
            return false;
        }
        return layer.oitPipelineSet() == RenderPipelines.OIT_PARTICLE;
    }

    /**
     * Pure pipeline-identity check usable in unit tests without bootstrapping {@link RenderPipelines}.
     */
    public static boolean isStandardPipelinePair(
            boolean translucent,
            Object layerPipeline,
            Object layerOitSet,
            Object expectedOpaquePipeline,
            Object expectedTranslucentPipeline,
            Object expectedOitSet
    ) {
        if (!translucent) {
            return layerPipeline != null && layerPipeline == expectedOpaquePipeline;
        }
        if (layerPipeline == null || layerPipeline != expectedTranslucentPipeline) {
            return false;
        }
        return layerOitSet != null && layerOitSet == expectedOitSet;
    }

    private static boolean inspectSubclass(Class<?> cls) {
        Class<?> current = cls;
        while (current != null && current != SingleQuadParticle.class && current != Object.class) {
            if (declaresMethod(current, "extract", QuadParticleRenderState.class, Camera.class, float.class)
                    || declaresMethod(current, "extractRotatedQuad", QuadParticleRenderState.class, Camera.class, Quaternionf.class, float.class)
                    || declaresMethod(current, "extractRotatedQuad", QuadParticleRenderState.class, Quaternionf.class, float.class, float.class, float.class, float.class)) {
                return false;
            }
            current = current.getSuperclass();
        }
        return current == SingleQuadParticle.class;
    }

    private static boolean declaresMethod(Class<?> cls, String name, Class<?>... params) {
        try {
            Method m = cls.getDeclaredMethod(name, params);
            return m != null;
        } catch (NoSuchMethodException e) {
            return false;
        } catch (Throwable t) {
            // Conservative: if reflection fails on a modded class, fall back to vanilla.
            return true;
        }
    }
}
