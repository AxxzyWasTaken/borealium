package org.aurora.borealium.particles;

import com.mojang.blaze3d.pipeline.PipelineCache;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.UniformType;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.oit.OitPipelineSet;
import net.minecraft.client.renderer.oit.OitStage;
import net.minecraft.resources.Identifier;
import org.aurora.borealium.BorealiumMod;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.compat.ModCompatMatrix;
import org.aurora.borealium.mixin.t2.RenderSystemAccessor;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/**
 * RenderPearl graphics pipelines for GPU-instanced billboard particles across opaque,
 * standard translucent, and 3-pass Weighted/Wavelet OIT rendering.
 *
 * <p>All 5 pipelines are registered via {@link RenderPipelines#registerOptional(RenderPipeline)}
 * during client initialization so {@code ShaderManager} precompiles them asynchronously on
 * startup and on every {@code F3+T} resource reload without blocking startup if a resource pack
 * breaks them. Verification tracks {@code RenderSystem.currentPipelineCache} identity so reload
 * transitions never compile mid-render-pass, never drop a frame of particles, and automatically
 * recover when a broken pack is fixed and reloaded.</p>
 */
public final class InstancedParticlePipelines {
    public static final String CAMERA_UNIFORM_NAME = "BorealiumParticleCamera";
    public static final Identifier SHADER_LOCATION =
            Identifier.fromNamespaceAndPath("borealium", "core/instanced_particle");

    public static final BindGroupLayout CAMERA_BIND_GROUP_LAYOUT = BindGroupLayout.builder()
            .withUniform(CAMERA_UNIFORM_NAME, UniformType.UNIFORM_BUFFER)
            .build();

    private static final RenderPipeline.Snippet BASE_SNIPPET = RenderPipeline.builder()
            .withVertexShader(SHADER_LOCATION)
            .withFragmentShader(SHADER_LOCATION)
            .withBindGroupLayout(BindGroupLayouts.GLOBALS)
            .withBindGroupLayout(BindGroupLayouts.PROJECTION)
            .withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
            .withBindGroupLayout(BindGroupLayouts.FOG)
            .withBindGroupLayout(BindGroupLayouts.SAMPLER0_SAMPLER2)
            .withBindGroupLayout(CAMERA_BIND_GROUP_LAYOUT)
            .withVertexBinding(0, InstancedParticleFormat.FORMAT)
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLE_STRIP)
            .withDepthStencilState(DepthStencilState.DEFAULT)
            .buildSnippet();

    public static final RenderPipeline OPAQUE = RenderPipeline.builder(BASE_SNIPPET)
            .withLocation(Identifier.fromNamespaceAndPath("borealium", "pipeline/instanced_opaque_particle"))
            .withColorTargetState(ColorTargetState.DEFAULT)
            .build();

    public static final RenderPipeline TRANSLUCENT = RenderPipeline.builder(BASE_SNIPPET)
            .withLocation(Identifier.fromNamespaceAndPath("borealium", "pipeline/instanced_translucent_particle"))
            .withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT))
            .build();

    public static final OitPipelineSet OIT = OitPipelineSet.builder(
            "borealium_instanced_particle",
            RenderPipeline.builder()
                    .withVertexShader(SHADER_LOCATION)
                    .withFragmentShader(SHADER_LOCATION)
                    .withBindGroupLayout(BindGroupLayouts.SAMPLER0_SAMPLER2)
                    .withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
                    .withBindGroupLayout(BindGroupLayouts.FOG)
                    .withBindGroupLayout(CAMERA_BIND_GROUP_LAYOUT)
                    .withVertexBinding(0, InstancedParticleFormat.FORMAT)
                    .withPrimitiveTopology(PrimitiveTopology.TRIANGLE_STRIP)
                    .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, false))
    ).build();

    private static final AtomicBoolean OPTIONAL_REGISTERED = new AtomicBoolean(false);

    // 0 = unchecked, 1 = verified compiled for lastVerifiedCache, -1 = failed for lastVerifiedCache
    private static volatile int compileStatus = 0;
    private static volatile Object lastVerifiedCache = null;

    private InstancedParticlePipelines() {}

    /**
     * Registers all 5 instanced particle pipelines as optional pipelines with MC's
     * {@link RenderPipelines} registry so {@code ShaderManager} compiles them asynchronously
     * during initial load and every {@code F3+T} resource reload.
     */
    public static void registerOptionalPipelines() {
        if (!OPTIONAL_REGISTERED.compareAndSet(false, true)) {
            return;
        }
        try {
            RenderPipelines.registerOptional(OPAQUE);
            RenderPipelines.registerOptional(TRANSLUCENT);
            RenderPipelines.registerOptional(OIT.getPipeline(OitStage.DEPTH_BOUNDS));
            RenderPipelines.registerOptional(OIT.getPipeline(OitStage.TRANSMITTANCE));
            RenderPipelines.registerOptional(OIT.getPipeline(OitStage.ACCUMULATE));
        } catch (IllegalAccessError | NoSuchMethodError e) {
            BorealiumMod.LOGGER.warn("Could not register optional GPU-instanced particle pipelines via RenderPipelines.registerOptional ({}); will verify lazily on render thread.", e.toString());
        }
    }

    /**
     * Fast hot-path check called per {@code SingleQuadParticle.extract}.
     *
     * <p>Requires {@code compileStatus > 0} AND matching {@code RenderSystem.currentPipelineCache}
     * identity so Frame 0, the first frame after an {@code F3+T} reload, and any driver/pack that
     * fails compilation fall back cleanly to vanilla without ever dropping a particle or triggering
     * synchronous compilation inside an active {@code RenderPass}.</p>
     */
    public static boolean isExtractionEnabled() {
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_ENTITY_PARTICLE_OPT) == 0) {
            return false;
        }
        if (compileStatus <= 0) {
            return false;
        }
        Object currentCache = currentPipelineCacheOrNull();
        if (currentCache == null || currentCache != lastVerifiedCache) {
            return false;
        }
        return !ModCompatMatrix.getInstance().irisShaderPackActive();
    }

    /**
     * Returns whether the instanced particle feature gate is enabled (before compile verification).
     */
    public static boolean isFeatureEnabled() {
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_ENTITY_PARTICLE_OPT) == 0) {
            return false;
        }
        return !ModCompatMatrix.getInstance().irisShaderPackActive();
    }

    /**
     * Called once per frame on the render thread from {@code QuadParticleFeatureRenderer.beginPrepare}
     * (strictly outside any active {@code RenderPass}) to verify all 5 instanced particle pipelines
     * against the active {@link PipelineCache}.
     *
     * <p>When {@code F3+T} swaps {@code RenderSystem.currentPipelineCache}, this method
     * automatically re-verifies the new cache (and recovers cleanly if a previously broken shader
     * pack was fixed).</p>
     */
    public static boolean ensureCompiledOnRenderThread() {
        Object currentCache = currentPipelineCacheOrNull();
        if (currentCache == null) {
            return false;
        }
        return verifyForCache(currentCache, InstancedParticlePipelines::probeAllFiveCompiled);
    }

    /**
     * Pure cache-identity-tracked verification state machine (package-private for unit tests).
     */
    static boolean verifyForCache(Object currentCache, BooleanSupplier compileProbe) {
        if (currentCache == null) {
            return false;
        }
        if (currentCache == lastVerifiedCache) {
            return compileStatus > 0;
        }
        boolean ok;
        try {
            ok = compileProbe.getAsBoolean();
        } catch (Throwable t) {
            ok = false;
            BorealiumMod.LOGGER.warn("GPU-instanced particle pipeline check threw {}; falling back to vanilla particle path.", t.toString());
        }
        compileStatus = ok ? 1 : -1;
        lastVerifiedCache = currentCache;
        if (!ok) {
            BorealiumMod.LOGGER.warn("GPU-instanced particle pipeline compilation failed; falling back to vanilla particle path until next resource reload.");
        }
        return ok;
    }

    /**
     * Pure extraction gate check against an explicit cache identity (package-private for unit tests).
     */
    static boolean isCompiledForCache(Object currentCache) {
        return compileStatus > 0 && currentCache != null && currentCache == lastVerifiedCache;
    }

    private static boolean probeAllFiveCompiled() {
        if (RenderSystem.tryGetDevice() == null) {
            return false;
        }
        return RenderSystem.getCompiledPipelineNullable(OPAQUE) != null
                && RenderSystem.getCompiledPipelineNullable(TRANSLUCENT) != null
                && RenderSystem.getCompiledPipelineNullable(OIT.getPipeline(OitStage.DEPTH_BOUNDS)) != null
                && RenderSystem.getCompiledPipelineNullable(OIT.getPipeline(OitStage.TRANSMITTANCE)) != null
                && RenderSystem.getCompiledPipelineNullable(OIT.getPipeline(OitStage.ACCUMULATE)) != null;
    }

    private static PipelineCache currentPipelineCacheOrNull() {
        try {
            return RenderSystemAccessor.borealium$getCurrentPipelineCache();
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Latches instanced particle rendering disabled for the active {@link PipelineCache} if a
     * compiled pipeline is unexpectedly unavailable at execute time.
     */
    public static void markCompileFailed() {
        if (compileStatus >= 0) {
            compileStatus = -1;
            BorealiumMod.LOGGER.warn("GPU-instanced particle pipeline unavailable during execute; reverting to vanilla particle path until next reload.");
        }
    }

    /**
     * Resets compile verification latch (e.g., on resource reload or in unit tests).
     */
    public static void resetCompileStatus() {
        compileStatus = 0;
        lastVerifiedCache = null;
    }

    public static RenderPipeline selectPipeline(OitStage oitStage, boolean translucent) {
        if (oitStage != null) {
            return OIT.getPipeline(oitStage);
        }
        return translucent ? TRANSLUCENT : OPAQUE;
    }
}
