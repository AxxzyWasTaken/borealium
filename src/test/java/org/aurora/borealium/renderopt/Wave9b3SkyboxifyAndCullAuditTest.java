package org.aurora.borealium.renderopt;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.dimension.DimensionType;
import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.cull.SectionCullSorter;
import org.aurora.borealium.shader2.DeferredSkyShaderPatcher;
import org.aurora.borealium.shader2.Shader2PipelineCoordinator;
import org.aurora.borealium.shader2.ShaderPackCompatGuard;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verification suite for Wave 9B-3 Item 3:
 * <ul>
 *   <li>{@code skyboxify@3.4} compatibility with Target #5 (Deferred Early-Z Sky):
 *       {@code skyboxify:core/custom_skybox.vsh} Reverse-Z far-plane patching and SPIR-V validation,
 *       per-{@code BlendFunction} pipeline cloning, compiled-pipeline identity tracking, kill-switch
 *       ({@code -Dborealium.deferredSkyboxify}), and mixin priority ordering.</li>
 *   <li>{@link SectionCullSorter} strict front-to-back distance monotonicity invariant used by
 *       both {@code SOLID} and {@code CUTOUT} terrain passes.</li>
 * </ul>
 */
final class Wave9b3SkyboxifyAndCullAuditTest {
    private static final String SKYBOXIFY_CUSTOM_SKYBOX_VSH = """
        #version 330
        #extension GL_ARB_separate_shader_objects : require

        layout(std140) uniform DynamicTransforms {
            mat4 ModelViewMat;
            vec4 ColorModulator;
            vec3 ModelOffset;
            mat4 TextureMat;
        };
        layout(std140) uniform Projection {
            mat4 ProjMat;
        };

        layout(location = 0) in vec3 Position;
        layout(location = 1) in vec2 UV0;

        layout(location = 0) out vec2 texCoord0;

        void main() {
            gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);
            texCoord0 = UV0;
        }
        """;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
        BorealiumMetrics.INSTANCE.setIrisShaderPackActive(false);
        ShaderPackCompatGuard.resetForTesting();
        DeferredSkyController.resetForTesting();
    }

    @AfterEach
    void tearDown() {
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
        BorealiumMetrics.INSTANCE.setIrisShaderPackActive(false);
        ShaderPackCompatGuard.resetForTesting();
        DeferredSkyController.resetForTesting();
    }

    @Test
    void skyboxifyIsSupportedByDefaultAndRespectsKillSwitch() {
        assertFalse(DeferredSkyController.UNSUPPORTED_SKY_MODS.contains(DeferredSkyController.MOD_SKYBOXIFY),
            "skyboxify must not be unconditionally blacklisted");
        assertTrue(DeferredSkyController.UNSUPPORTED_SKY_MODS.contains("nuit"));
        assertTrue(DeferredSkyController.UNSUPPORTED_SKY_MODS.contains("fabricskyboxes"));
        assertTrue(DeferredSkyController.UNSUPPORTED_SKY_MODS.contains("distant_horizons"));

        // With skyboxify loaded and kill-switch ON (default): Overworld deferred sky is active
        DeferredSkyController.setSkyboxifyLoadedForTesting(true);
        assertTrue(DeferredSkyController.isDeferredSkyboxifyEnabled());
        assertFalse(DeferredSkyController.hasUnsupportedSkyMod());
        assertTrue(DeferredSkyController.canDefer(DimensionType.Skybox.OVERWORLD, true, true, false));
        assertTrue(DeferredSkyController.canDefer(DimensionType.Skybox.OVERWORLD, false, true, false));
        assertTrue(DeferredSkyController.canDefer(DimensionType.Skybox.OVERWORLD, true, true, true));

        // With kill-switch OFF (-Dborealium.deferredSkyboxify=false): cleanly stands down when skyboxify is loaded
        DeferredSkyController.setDeferredSkyboxifyForTesting(false);
        assertTrue(DeferredSkyController.hasUnsupportedSkyMod());
        assertFalse(DeferredSkyController.canDefer(DimensionType.Skybox.OVERWORLD, true, true, false));

        // Without skyboxify loaded: kill-switch OFF does not affect vanilla deferred sky
        DeferredSkyController.setSkyboxifyLoadedForTesting(false);
        assertFalse(DeferredSkyController.hasUnsupportedSkyMod());
        assertTrue(DeferredSkyController.canDefer(DimensionType.Skybox.OVERWORLD, true, true, false));
    }

    @Test
    void skyboxifyCustomSkyboxVertexShaderPatchesAndCompilesForVulkanAndOpenGl() throws Exception {
        ShaderDefines farPlaneDefines = ShaderDefines.builder()
            .define(DeferredSkyShaderPatcher.DEFINE_SKY_FAR_PLANE)
            .build();

        // Untouched when DEFINE_SKY_FAR_PLANE is absent
        assertFalse(DeferredSkyShaderPatcher.isDeferredSkyVertexShader(
            DeferredSkyShaderPatcher.SKYBOXIFY_CUSTOM_SKYBOX_SHADER, ShaderType.VERTEX, ShaderDefines.EMPTY));
        assertEquals(SKYBOXIFY_CUSTOM_SKYBOX_VSH,
            DeferredSkyShaderPatcher.patchVertexShader(
                DeferredSkyShaderPatcher.SKYBOXIFY_CUSTOM_SKYBOX_SHADER,
                ShaderType.VERTEX,
                SKYBOXIFY_CUSTOM_SKYBOX_VSH,
                ShaderDefines.EMPTY));

        // Patched via Shader2PipelineCoordinator when DEFINE_SKY_FAR_PLANE is present
        assertTrue(DeferredSkyShaderPatcher.isDeferredSkyVertexShader(
            DeferredSkyShaderPatcher.SKYBOXIFY_CUSTOM_SKYBOX_SHADER, ShaderType.VERTEX, farPlaneDefines));
        String patched = Shader2PipelineCoordinator.transformShader(
            DeferredSkyShaderPatcher.SKYBOXIFY_CUSTOM_SKYBOX_SHADER,
            SKYBOXIFY_CUSTOM_SKYBOX_VSH,
            ShaderType.VERTEX,
            farPlaneDefines);
        assertTrue(patched.contains(DeferredSkyShaderPatcher.CLAMP_MARKER));
        assertTrue(patched.contains("gl_Position.z = 0.0;"));
        assertTrue(patched.contains("gl_Position.z = -gl_Position.w;"));
        assertTrue(patched.contains("texCoord0 = UV0;"), "UV0 passthrough must stay intact");

        // Compile patched vertex shader for both Vulkan (0..1 Reverse-Z) and OpenGL (-w..w)
        Path vshFile = Files.writeString(tempDir.resolve("custom_skybox.vert"), patched, StandardCharsets.UTF_8);

        Path vkSpv = tempDir.resolve("custom_skybox.vk.vert.spv");
        runCmd(List.of(
            "glslc", "--target-env=vulkan1.2", "-fauto-bind-uniforms", "-O", "-Werror",
            "-DRENDERPEARL_DEPTH_IS_ZERO_TO_ONE",
            "-D" + DeferredSkyShaderPatcher.DEFINE_SKY_FAR_PLANE,
            "-o", vkSpv.toString(), vshFile.toString()));
        runCmd(List.of("spirv-val", "--target-env", "vulkan1.2", vkSpv.toString()));

        Path glSpv = tempDir.resolve("custom_skybox.gl.vert.spv");
        runCmd(List.of(
            "glslc", "--target-env=vulkan1.2", "-fauto-bind-uniforms", "-O", "-Werror",
            "-D" + DeferredSkyShaderPatcher.DEFINE_SKY_FAR_PLANE,
            "-o", glSpv.toString(), vshFile.toString()));
        runCmd(List.of("spirv-val", "--target-env", "vulkan1.2", glSpv.toString()));
    }

    @Test
    void distinctSkyboxifyBlendPipelinesCloneIndependentlyAndTrackByCompiledIdentity() {
        Identifier sharedLocation = Identifier.fromNamespaceAndPath("skyboxify", "pipeline/custom_skybox");
        Identifier customShader = Identifier.fromNamespaceAndPath("skyboxify", "core/custom_skybox");

        RenderPipeline translucentPipe = RenderPipeline.builder()
            .withLocation(sharedLocation)
            .withVertexShader(customShader)
            .withFragmentShader(customShader)
            .withColorTargetState(0, new ColorTargetState(Optional.of(BlendFunction.TRANSLUCENT), GpuFormat.RGBA8_UNORM, 7))
            .withPrimitiveTopology(PrimitiveTopology.QUADS)
            .withVertexBinding(0, DefaultVertexFormat.POSITION_TEX)
            .build();

        RenderPipeline additivePipe = RenderPipeline.builder()
            .withLocation(sharedLocation)
            .withVertexShader(customShader)
            .withFragmentShader(customShader)
            .withColorTargetState(0, new ColorTargetState(Optional.of(BlendFunction.ADDITIVE), GpuFormat.RGBA8_UNORM, 7))
            .withPrimitiveTopology(PrimitiveTopology.QUADS)
            .withVertexBinding(0, DefaultVertexFormat.POSITION_TEX)
            .build();

        RenderPipeline opaquePipe = RenderPipeline.builder()
            .withLocation(sharedLocation)
            .withVertexShader(customShader)
            .withFragmentShader(customShader)
            .withColorTargetState(0, new ColorTargetState(Optional.empty(), GpuFormat.RGBA8_UNORM, 7))
            .withPrimitiveTopology(PrimitiveTopology.QUADS)
            .withVertexBinding(0, DefaultVertexFormat.POSITION_TEX)
            .build();

        assertTrue(DeferredSkyController.isSkyboxifyCustomPipeline(translucentPipe));
        assertTrue(DeferredSkyController.isSkyboxifyCustomPipeline(additivePipe));
        assertTrue(DeferredSkyController.isSkyboxifyCustomPipeline(opaquePipe));

        DeferredSkyController.setDrawingDeferredSkyForTesting(true);
        RenderPipeline farTranslucent = DeferredSkyController.mapPipelineForDeferredSky(translucentPipe);
        RenderPipeline farAdditive = DeferredSkyController.mapPipelineForDeferredSky(additivePipe);
        RenderPipeline farOpaque = DeferredSkyController.mapPipelineForDeferredSky(opaquePipe);
        DeferredSkyController.setDrawingDeferredSkyForTesting(false);

        assertNotSame(farTranslucent, farAdditive, "Distinct BlendFunctions sharing one location must clone separately");
        assertNotSame(farTranslucent, farOpaque);
        assertFalse(DeferredSkyController.isSkyboxifyCustomPipeline(farTranslucent),
            "Already-cloned far-plane pipeline must not re-match as base skyboxify pipeline");

        // Verify Reverse-Z Early-Z far-plane depth state + preserved blend & RGB writeMask=7
        assertEquals(CompareOp.GREATER_THAN_OR_EQUAL, farTranslucent.getDepthStencilState().depthTest());
        assertFalse(farTranslucent.getDepthStencilState().writeDepth());
        assertEquals(Optional.of(BlendFunction.TRANSLUCENT), farTranslucent.getColorTargetStates().get(0).blendFunction());
        assertEquals(7, farTranslucent.getColorTargetStates().get(0).writeMask());
        assertEquals(Optional.of(BlendFunction.ADDITIVE), farAdditive.getColorTargetStates().get(0).blendFunction());
        assertEquals(Optional.empty(), farOpaque.getColorTargetStates().get(0).blendFunction());

        // CompiledRenderPipeline identity registration distinguishes all 3 blend modes
        CompiledRenderPipeline c1 = new StubCompiledPipeline();
        CompiledRenderPipeline c2 = new StubCompiledPipeline();
        CompiledRenderPipeline c3 = new StubCompiledPipeline();
        DeferredSkyController.registerCompiledSkyPipeline(translucentPipe, c1);
        DeferredSkyController.registerCompiledSkyPipeline(additivePipe, c2);
        DeferredSkyController.registerCompiledSkyPipeline(farTranslucent, c3); // must be ignored

        assertSame(translucentPipe, DeferredSkyController.lookupRegisteredBaseForTesting(c1));
        assertSame(additivePipe, DeferredSkyController.lookupRegisteredBaseForTesting(c2));
        assertNull(DeferredSkyController.lookupRegisteredBaseForTesting(c3));

        DeferredSkyController.clearCompiledSkyPipelines();
        assertNull(DeferredSkyController.lookupRegisteredBaseForTesting(c1));
        assertNull(DeferredSkyController.lookupRegisteredBaseForTesting(c2));
    }

    @Test
    void frontendRenderPassDeferredSkyMixinPriorityRunsBeforePipelineElision() throws Exception {
        int skyPriority = readMixinPriority(
            "org/aurora/borealium/mixin/renderopt/FrontendRenderPassDeferredSkyMixin.class");
        int elisionPriority = readMixinPriority(
            "org/aurora/borealium/mixin/p2uma/FrontendRenderPassMixin.class");
        assertTrue(skyPriority < elisionPriority,
            "Deferred sky pipeline remap (" + skyPriority + ") must run strictly before elision ("
                + elisionPriority + ")");
        assertEquals(900, skyPriority);
        assertEquals(1000, elisionPriority);
    }

    @Test
    void sectionCullSorterProducesStrictFrontToBackOrderForOpaqueAndCutoutSections() {
        SectionCullSorter sorter = new SectionCullSorter(64);
        // 16 sections at staggered distances (far -> near -> mid -> behind -> near)
        float[] centersX = {120f, 16f, 64f, 200f, 8f, 48f, 96f, 32f, 160f, 24f, 80f, 140f, 12f, 56f, 110f, 4f};
        for (int i = 0; i < centersX.length; i++) {
            float x = centersX[i];
            sorter.setSectionBounds(i, x - 8f, -8f, -8f, x + 8f, 8f, 8f);
        }

        int visible = sorter.cullAndSort(centersX.length, false, 0f, 0f, 0f, 0f, false);
        assertEquals(centersX.length, visible);

        float prevDistSq = -1.0f;
        for (int k = 0; k < visible; k++) {
            int idx = sorter.getSortedIndex(k);
            float cx = centersX[idx];
            float distSq = cx * cx;
            assertTrue(distSq >= prevDistSq,
                "Expected monotonic front-to-back distance at k=" + k + ": prev=" + prevDistSq + " cur=" + distSq);
            prevDistSq = distSq;
        }
    }

    private static final class StubCompiledPipeline implements CompiledRenderPipeline {
        @Override
        public boolean isClosed() {
            return false;
        }

        @Override
        public void close() {
        }
    }

    private static int readMixinPriority(String classResource) throws IOException {
        try (InputStream is = Wave9b3SkyboxifyAndCullAuditTest.class.getResourceAsStream("/" + classResource)) {
            assertNotNull(is, "Missing compiled mixin class: " + classResource);
            ClassNode cn = new ClassNode();
            new ClassReader(is).accept(cn, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            assertNotNull(cn.invisibleAnnotations, "Expected @Mixin annotation on " + classResource);
            for (AnnotationNode ann : cn.invisibleAnnotations) {
                if ("Lorg/spongepowered/asm/mixin/Mixin;".equals(ann.desc)) {
                    if (ann.values != null) {
                        for (int i = 0; i + 1 < ann.values.size(); i += 2) {
                            if ("priority".equals(ann.values.get(i))) {
                                return ((Number) ann.values.get(i + 1)).intValue();
                            }
                        }
                    }
                    return 1000;
                }
            }
            fail("Missing @Mixin annotation on " + classResource);
            return -1;
        }
    }

    private static String runCmd(List<String> cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = p.waitFor();
        if (code != 0) {
            fail("Command failed (exit " + code + "): " + String.join(" ", cmd) + "\n" + output);
        }
        return output;
    }
}
