package org.aurora.borealium.renderopt;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.client.renderer.CloudRenderer;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.oit.OitRenderPassProvider;
import net.minecraft.client.renderer.oit.OitStage;
import net.minecraft.resources.Identifier;

import java.util.Optional;

/**
 * Non-mixin helper for MC 26.3 Wavelet OIT cloud fast paths and composite uniform bindings:
 * <ul>
 *   <li><b>OIT composite coefficient sampler name:</b> MC 26.3 {@code LevelRenderer.executeOit()}
 *       and {@code oit_sample.glsl} bind transmittance targets as {@code "Coeff0"},
 *       {@code "Coeff1"}, ... via {@link #oitCoeffUniformName(int)}.</li>
 *   <li><b>Fast Path A ({@code CloudStatus.FANCY} on clouds-only frames):</b> Draws fancy
 *       extruded clouds directly inside the already-open {@code mainPass} as 2 in-tile draws
 *       (Pass 1: depth-only {@code WRITE_NONE} + reversed-Z {@code GREATER_THAN_OR_EQUAL} +
 *       {@code writeDepth=true}; Pass 2: color {@code BlendFunction.TRANSLUCENT} +
 *       {@code CompareOp.EQUAL} + {@code writeDepth=false}), preventing internal cloud
 *       self-overdraw while eliding all 10 OIT targets, {@code oitCloudDepth},
 *       {@code BLIT_DEPTH_DURING_DEPTH_BOUNDS}, all 3 OIT stages, and {@code OIT_COMPOSITE}.</li>
 *   <li><b>Fast Path B ({@code CloudStatus.FAST} alongside translucent terrain/features):</b>
 *       Since {@link RenderPipelines#OIT_FLAT_CLOUDS} has {@code writeDepth=false} on all 3
 *       {@link OitStage}s, renders flat clouds directly against {@code mainDepth}, eliminating
 *       {@code oitCloudDepth} allocation/clear and {@code BLIT_DEPTH_DURING_DEPTH_BOUNDS}.</li>
 * </ul>
 */
public final class OitCloudFastPath {
    public static final String OIT_COEFF_UNIFORM_PREFIX = "Coeff";

    /**
     * Pass 1 of Fast Path A: depth-only pre-pass matching {@link RenderPipelines#CLOUDS} shaders,
     * bind groups, cull state, and reversed-Z depth test ({@code GREATER_THAN_OR_EQUAL},
     * {@code writeDepth=true}) with {@link ColorTargetState#WRITE_NONE}.
     */
    public static final RenderPipeline FANCY_CLOUDS_DEPTH_PREPASS = RenderPipeline.builder()
            .withLocation(Identifier.fromNamespaceAndPath("borealium", "pipeline/oit_fancy_clouds_depth"))
            .withVertexShader("core/clouds")
            .withFragmentShader("core/clouds")
            .withBindGroupLayout(BindGroupLayouts.GLOBALS)
            .withBindGroupLayout(BindGroupLayouts.PROJECTION)
            .withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
            .withBindGroupLayout(BindGroupLayouts.FOG)
            .withBindGroupLayout(BindGroupLayouts.CLOUD_INFO)
            .withColorTargetState(new ColorTargetState(
                    Optional.empty(),
                    GpuFormat.RGBA8_UNORM,
                    ColorTargetState.WRITE_NONE))
            .withPrimitiveTopology(PrimitiveTopology.QUADS)
            .withCull(true)
            .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, true))
            .build();

    /**
     * Pass 2 of Fast Path A: translucent color pass matching {@link RenderPipelines#CLOUDS}
     * with {@link CompareOp#EQUAL} and {@code writeDepth=false} so only the front-most cloud
     * face written in Pass 1 is shaded and blended once.
     */
    public static final RenderPipeline FANCY_CLOUDS_COLOR_PASS = RenderPipeline.builder()
            .withLocation(Identifier.fromNamespaceAndPath("borealium", "pipeline/oit_fancy_clouds_color"))
            .withVertexShader("core/clouds")
            .withFragmentShader("core/clouds")
            .withBindGroupLayout(BindGroupLayouts.GLOBALS)
            .withBindGroupLayout(BindGroupLayouts.PROJECTION)
            .withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
            .withBindGroupLayout(BindGroupLayouts.FOG)
            .withBindGroupLayout(BindGroupLayouts.CLOUD_INFO)
            .withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT))
            .withPrimitiveTopology(PrimitiveTopology.QUADS)
            .withCull(true)
            .withDepthStencilState(new DepthStencilState(CompareOp.EQUAL, false))
            .build();

    private OitCloudFastPath() {}

    /**
     * Returns the exact uniform sampler name expected by MC 26.3 {@code OIT_COMPOSITE}
     * ({@code oit_sample.glsl}): {@code "Coeff0"}, {@code "Coeff1"}, etc.
     */
    public static String oitCoeffUniformName(int index) {
        return OIT_COEFF_UNIFORM_PREFIX + index;
    }

    /**
     * Verifies at runtime that all 3 stages of {@link RenderPipelines#OIT_FLAT_CLOUDS} have
     * {@code writeDepth == false}, making direct rendering against {@code mainDepth} safe.
     */
    public static boolean isFlatCloudsDepthReadOnly() {
        for (OitStage stage : OitStage.values()) {
            RenderPipeline pipeline = RenderPipelines.OIT_FLAT_CLOUDS.getPipeline(stage);
            if (pipeline == null) {
                return false;
            }
            DepthStencilState ds = pipeline.getDepthStencilState();
            if (ds != null && ds.writeDepth()) {
                return false;
            }
        }
        return true;
    }

    /**
     * Executes Fast Path A: renders {@code CloudStatus.FANCY} clouds directly inside the
     * already-open {@code mainPass} as 2 in-tile draws (depth pre-pass + {@code EQUAL} color pass).
     */
    public static void renderFancyCloudsInMainPass(CloudRenderer cloudRenderer, RenderPass mainPass) {
        if (!(cloudRenderer instanceof CloudRendererOitAccess access)
                || !access.renderopt$hasRenderableClouds()) {
            return;
        }
        mainPass.pushDebugGroup(() -> "Clouds");
        RenderSystem.bindDefaultUniforms(mainPass);
        access.renderopt$drawWithPipeline(mainPass, FANCY_CLOUDS_DEPTH_PREPASS);
        access.renderopt$drawWithPipeline(mainPass, FANCY_CLOUDS_COLOR_PASS);
        mainPass.popDebugGroup();
    }

    /**
     * Executes Fast Path B for a single {@link OitStage}: renders {@code OIT_FLAT_CLOUDS} directly
     * against {@code mainDepth} (bound inside {@code cloudParams}) without allocating
     * {@code oitCloudDepth} or running {@code BLIT_DEPTH_DURING_DEPTH_BOUNDS}.
     */
    public static void renderFastCloudsOitDirect(
            CloudRenderer cloudRenderer,
            OitStage stage,
            OitRenderPassProvider.Parameters cloudParams) {
        if (!(cloudRenderer instanceof CloudRendererOitAccess access)
                || !access.renderopt$hasRenderableClouds()) {
            return;
        }
        RenderPipeline pipeline = RenderPipelines.OIT_FLAT_CLOUDS.getPipeline(stage);
        try (RenderPass pass = OitRenderPassProvider.createRenderPass(stage, () -> "Clouds", cloudParams)) {
            access.renderopt$drawWithPipeline(pass, pipeline);
        }
    }
}
