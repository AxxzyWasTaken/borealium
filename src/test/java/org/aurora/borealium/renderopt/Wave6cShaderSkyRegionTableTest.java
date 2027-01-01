package org.aurora.borealium.renderopt;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import net.caffeinemc.mods.sodium.client.util.FogParameters;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.dimension.DimensionType;
import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.shader.BorealiumShaderOptimizer;
import org.aurora.borealium.shader.BorealiumShaderTransformer;
import org.aurora.borealium.shader.ShaderSpecializationKey;
import org.aurora.borealium.shader.TerrainFadeTracker;
import org.aurora.borealium.shader2.DeferredSkyShaderPatcher;
import org.aurora.borealium.shader2.Shader2Caps;
import org.aurora.borealium.shader2.Shader2PipelineCoordinator;
import org.aurora.borealium.shader2.ShaderPackCompatGuard;
import org.aurora.borealium.shader2.TerrainFp16Optimizer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lwjgl.system.MemoryUtil;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive Wave 6C verification for:
 * <ol>
 *   <li>Target #1B: {@code PipelineBuilderShader2Mixin} priority fix (950 &lt; 1000), end-to-end
 *       V3 -&gt; {@code TerrainFp16Optimizer} ({@code AGX3_TEX_W16} + FP16) with ZERO extra
 *       varyings, active {@code FOG_PER_VERTEX} across MC 26.3 render distances (RD 8..32),
 *       stock-Sodium {@code NO_FADE} routing, and {@code -Dborealium.terrainFogFadeOpt=false}.</li>
 *   <li>Target #5: Deferred Early-Z Overworld sky gating, priority ordering ahead of OIT/clouds,
 *       far-plane pipeline cloning ({@code GREATER_THAN_OR_EQUAL}, {@code writeDepth=false}),
 *       {@code DeferredSkyShaderPatcher} on all 4 sky vertex shaders, and SPIR-V validation under
 *       both Vulkan ({@code RENDERPEARL_DEPTH_IS_ZERO_TO_ONE}) and OpenGL depth conventions.</li>
 *   <li>Target #4: {@code u_RegionTable[256]} UBO + {@code gl_BaseInstance} config gating,
 *       extended bind group layout, bit-exact 32 B {@code std140} entry packing, indirect
 *       {@code firstInstance} patching, and SPIR-V validation proving zero push constants and
 *       {@code BuiltIn BaseInstance}.</li>
 * </ol>
 */
final class Wave6cShaderSkyRegionTableTest {
    private static final Pattern NAMESPACED_INCLUDE =
        Pattern.compile("^\\s*#include\\s+<([a-z0-9_.-]+):([^>]+)>\\s*$", Pattern.MULTILINE);
    private static final Pattern OUT_VARYING_LINE =
        Pattern.compile("(?m)^\\s*layout\\s*\\(\\s*location\\s*=\\s*\\d+\\s*\\)\\s*(?:flat\\s+)?out\\b");

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
        BorealiumMetrics.INSTANCE.setIrisShaderPackActive(false);
        Shader2Caps.resetForTesting();
        ShaderPackCompatGuard.resetForTesting();
        BorealiumShaderOptimizer.setTerrainFogFadeOptForTesting(null);
        TerrainFadeTracker.clearAll();
        DeferredSkyController.resetForTesting();
        RegionTableConfig.resetForTesting();
    }

    @AfterEach
    void tearDown() {
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
        BorealiumMetrics.INSTANCE.setIrisShaderPackActive(false);
        Shader2Caps.resetForTesting();
        ShaderPackCompatGuard.resetForTesting();
        BorealiumShaderOptimizer.setTerrainFogFadeOptForTesting(null);
        TerrainFadeTracker.clearAll();
        DeferredSkyController.resetForTesting();
        RegionTableConfig.resetForTesting();
    }

    // =========================================================================
    // Target #1B: FP16 Priority Fix + Active FOG_PER_VERTEX / NO_FADE
    // =========================================================================

    @Test
    void pipelineBuilderMixinPriorityEnsuresV3RunsBeforeFp16() throws Exception {
        int shader2Priority = readMixinPriority("org/aurora/borealium/mixin/p2shader/PipelineBuilderShader2Mixin.class");
        int t2Priority = readMixinPriority("org/aurora/borealium/mixin/t2/PipelineBuilderMixin.class");
        // MixinExtras @WrapOperation wraps higher-priority mixins OUTSIDE lower-priority mixins,
        // so higher priority (1000 = Track 2 V3) executes FIRST and passes V3 GLSL into lower
        // priority (950 = Shader2 TerrainFp16Optimizer).
        assertTrue(
            shader2Priority < t2Priority,
            "PipelineBuilderShader2Mixin priority (" + shader2Priority
                + ") must be strictly below PipelineBuilderMixin priority (" + t2Priority + ")"
        );
        assertEquals(950, shader2Priority);
        assertEquals(1000, t2Priority);

        // Also verify LevelRendererDeferredSkyMixin runs strictly before LevelRendererOitOptMixin (clouds/OIT)
        int skyPriority = readMixinPriority("org/aurora/borealium/mixin/renderopt/LevelRendererDeferredSkyMixin.class");
        int oitPriority = readMixinPriority("org/aurora/borealium/mixin/renderopt/LevelRendererOitOptMixin.class");
        assertTrue(
            skyPriority < oitPriority,
            "Deferred sky must inject at executeSolid TAIL before clouds/OIT (" + skyPriority + " < " + oitPriority + ")"
        );
        assertEquals(900, skyPriority);
    }

    private static int readMixinPriority(String classResource) throws IOException {
        try (InputStream is = Wave6cShaderSkyRegionTableTest.class.getResourceAsStream("/" + classResource)) {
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
                    return 1000; // Sponge Mixin default priority
                }
            }
            fail("Missing @Mixin annotation on " + classResource);
            return -1;
        }
    }

    @Test
    void v3ThenFp16ChainCompilesAllSixTerrainVariantsWithZeroExtraVaryings() throws Exception {
        Shader2Caps.setShaderFloat16ForTesting(true);
        String rawVsh = readClasspathText("/assets/sodium/shaders/blocks/block_layer_opaque.vsh");
        String rawFsh = readClasspathText("/assets/sodium/shaders/blocks/block_layer_opaque.fsh");

        record Variant(String name, ShaderDefines defines, boolean expectFp16, boolean expectRegionTable, boolean expectFadeNone) {}
        List<Variant> variants = List.of(
            new Variant("solid_nofade_pvfog_regtable",
                ShaderDefines.builder()
                    .define("VULKAN")
                    .define(BorealiumShaderOptimizer.DEFINE_V3)
                    .define(BorealiumShaderOptimizer.DEFINE_FADE_NONE)
                    .define(BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST)
                    .define(BorealiumShaderOptimizer.DEFINE_FOG_PER_VERTEX)
                    .define(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY)
                    .define(BorealiumShaderOptimizer.DEFINE_REGION_TABLE_UBO)
                    .build(),
                true, true, true),
            new Variant("cutout05_nofade_pvfog_regtable",
                ShaderDefines.builder()
                    .define("VULKAN")
                    .define("ALPHA_CUTOUT", "0.5")
                    .define(BorealiumShaderOptimizer.DEFINE_V3)
                    .define(BorealiumShaderOptimizer.DEFINE_FADE_NONE)
                    .define(BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST)
                    .define(BorealiumShaderOptimizer.DEFINE_FOG_PER_VERTEX)
                    .define(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY)
                    .define(BorealiumShaderOptimizer.DEFINE_REGION_TABLE_UBO)
                    .build(),
                true, true, true),
            new Variant("cutout01_fadefog_regtable",
                ShaderDefines.builder()
                    .define("VULKAN")
                    .define("ALPHA_CUTOUT", "0.1")
                    .define(BorealiumShaderOptimizer.DEFINE_V3)
                    .define(BorealiumShaderOptimizer.DEFINE_FADE_FOG)
                    .define(BorealiumShaderOptimizer.DEFINE_EXACT_NEAREST)
                    .define(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY)
                    .define(BorealiumShaderOptimizer.DEFINE_REGION_TABLE_UBO)
                    .build(),
                true, true, false),
            new Variant("solid_rgss_nofade_pvfog",
                ShaderDefines.builder()
                    .define("VULKAN")
                    .define(BorealiumShaderOptimizer.DEFINE_V3)
                    .define(BorealiumShaderOptimizer.DEFINE_FADE_NONE)
                    .define(BorealiumShaderOptimizer.DEFINE_USE_RGSS)
                    .define(BorealiumShaderOptimizer.DEFINE_FOG_PER_VERTEX)
                    .define(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY)
                    .define(BorealiumShaderOptimizer.DEFINE_REGION_TABLE_UBO)
                    .build(),
                true, true, true),
            new Variant("solid_fadefog_pushconst",
                ShaderDefines.builder()
                    .define("VULKAN")
                    .define(BorealiumShaderOptimizer.DEFINE_V3)
                    .define(BorealiumShaderOptimizer.DEFINE_FADE_FOG)
                    .define(BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST)
                    .define(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY)
                    .build(),
                true, false, false),
            new Variant("oit_accumulate_regtable",
                ShaderDefines.builder()
                    .define("VULKAN")
                    .define("OIT")
                    .define("OIT_ACCUMULATE")
                    .define(BorealiumShaderOptimizer.DEFINE_V3)
                    .define(BorealiumShaderOptimizer.DEFINE_FADE_FOG)
                    .define(BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST)
                    .define(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY)
                    .define(BorealiumShaderOptimizer.DEFINE_REGION_TABLE_UBO)
                    .build(),
                false, true, false)
        );

        for (Variant v : variants) {
            // Exact runtime order after priority fix: Track 2 V3 FIRST, then Shader2 TerrainFp16 SECOND
            String v3Vs = BorealiumShaderTransformer.transform(
                BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, rawVsh, ShaderType.VERTEX, v.defines()
            );
            String finalVs = Shader2PipelineCoordinator.transformShader(
                BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, v3Vs, ShaderType.VERTEX, v.defines()
            );
            String v3Fs = BorealiumShaderTransformer.transform(
                BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, rawFsh, ShaderType.FRAGMENT, v.defines()
            );
            String finalFs = Shader2PipelineCoordinator.transformShader(
                BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, v3Fs, ShaderType.FRAGMENT, v.defines()
            );

            assertFalse(
                BorealiumShaderTransformer.isCompanionTerrainPatchDetected(),
                "V3 -> FP16 chain must NEVER trip companionTerrainPatchDetected on " + v.name()
            );

            if (v.expectFp16()) {
                assertTrue(finalFs.contains("GL_EXT_shader_explicit_arithmetic_types_float16"),
                    "Expected FP16 extension on " + v.name());
                assertTrue(finalFs.contains("f16vec4 color;"),
                    "Expected AGX3_TEX_W16 f16vec4 color on " + v.name());
                assertTrue(TerrainFp16Optimizer.isTrustedTerrainFp16Fragment(finalFs),
                    "FP16 output must be trusted by TerrainSpirvOptimizer on " + v.name());
            } else {
                assertFalse(finalFs.contains("f16vec4"), "OIT pass must remain strictly FP32 on " + v.name());
            }

            // Compile VS and FS with real glslc + spirv-val + inspect SPIR-V disassembly
            Path vsSrc = tempDir.resolve(v.name() + ".vert");
            Path fsSrc = tempDir.resolve(v.name() + ".frag");
            Path vsSpv = tempDir.resolve(v.name() + ".vert.spv");
            Path fsSpv = tempDir.resolve(v.name() + ".frag.spv");
            Files.writeString(vsSrc, resolveIncludes(finalVs), StandardCharsets.UTF_8);
            Files.writeString(fsSrc, resolveIncludes(finalFs), StandardCharsets.UTF_8);

            runCmd(buildGlslcCmd(v.defines(), vsSrc, vsSpv));
            runCmd(buildGlslcCmd(v.defines(), fsSrc, fsSpv));
            runCmd(List.of("spirv-val", "--target-env", "vulkan1.2", vsSpv.toString()));
            runCmd(List.of("spirv-val", "--target-env", "vulkan1.2", fsSpv.toString()));

            String vsDis = runCmd(List.of("spirv-dis", vsSpv.toString()));
            String fsDis = runCmd(List.of("spirv-dis", fsSpv.toString()));

            if (v.expectFp16()) {
                assertTrue(fsDis.contains("OpCapability Float16"),
                    "SPIR-V fragment shader must contain OpCapability Float16 on " + v.name());
            }
            if (v.expectRegionTable()) {
                assertTrue(vsDis.contains("BuiltIn BaseInstance"),
                    "RegionTable VS must read BuiltIn BaseInstance on " + v.name());
                assertTrue(vsDis.contains("OpName %u_RegionTable"),
                    "RegionTable VS must declare u_RegionTable UBO on " + v.name());
                assertFalse(vsDis.contains("PushConstant"),
                    "RegionTable VS must contain ZERO PushConstant declarations on " + v.name());
            } else {
                assertTrue(vsDis.contains("PushConstant"),
                    "Push-constant fallback VS must retain PushConstant on " + v.name());
            }
            if (v.expectFadeNone()) {
                assertFalse(vsDis.contains("OpName %v_fadeFactor"),
                    "NO_FADE VS must omit v_fadeFactor varying on " + v.name());
                assertFalse(vsDis.contains("OpImageFetch"),
                    "NO_FADE VS must emit ZERO u_SectionTimeInfo texelFetch on " + v.name());
                assertFalse(fsDis.contains("OpName %v_fadeFactor"),
                    "NO_FADE FS must omit v_fadeFactor varying on " + v.name());
            }
            if (v.defines().flags().contains(BorealiumShaderOptimizer.DEFINE_FOG_PER_VERTEX)) {
                assertTrue(vsDis.contains("OpName %v_FogFactor"), "FOG_PER_VERTEX VS must output v_FogFactor on " + v.name());
                assertFalse(vsDis.contains("OpName %v_FragDistance"), "FOG_PER_VERTEX VS must omit v_FragDistance on " + v.name());
                assertFalse(fsDis.contains("OpName %v_FragDistance"), "FOG_PER_VERTEX FS must omit v_FragDistance on " + v.name());
            }
            // Guarantee zero extra varyings: solid NO_FADE + FOG_PER_VERTEX uses only locations 0..2 in FS
            if ("solid_nofade_pvfog_regtable".equals(v.name())) {
                assertFalse(fsDis.contains("Location 3"), "Solid NO_FADE + FOG_PER_VERTEX FS must use only locations 0..2");
                assertFalse(fsDis.contains("Location 4"), "Solid NO_FADE + FOG_PER_VERTEX FS must use only locations 0..2");
            }
        }
    }

    @Test
    void perVertexFogActivatesAcrossMc263RenderDistancesAndDirectNoFadeWorks() {
        // MC 26.3 renderSpan = clamp(rdBlocks / 10, 4, 64)
        int[] rds = { 8, 12, 16, 24, 32 };
        for (int rd : rds) {
            float rdBlocks = rd * 16.0f;
            float renderSpan = Math.max(4.0f, Math.min(64.0f, rdBlocks / 10.0f));
            FogParameters fog = new FogParameters(0.7f, 0.8f, 1.0f, 1.0f, rdBlocks * 0.5f, rdBlocks, rdBlocks - renderSpan, rdBlocks);
            assertTrue(
                TerrainFadeTracker.updateFogSafety(fog, false),
                "FOG_PER_VERTEX must activate at MC 26.3 RD=" + rd + " (renderSpan=" + renderSpan + ")"
            );
            assertTrue(BorealiumShaderOptimizer.isPerVertexFogActive());
        }

        // Dense/underwater fog immediately disables FOG_PER_VERTEX
        FogParameters underwater = new FogParameters(0.0f, 0.1f, 0.3f, 1.0f, 0.0f, 96.0f, 172.8f, 192.0f);
        assertFalse(TerrainFadeTracker.updateFogSafety(underwater, true));
        assertFalse(BorealiumShaderOptimizer.isPerVertexFogActive());

        // Direct fadeDisabled (fadeSeconds == 0.0) emits DEFINE_FADE_NONE directly in stock Sodium
        TerrainFadeTracker.recordFadeInSeconds(0.0);
        assertTrue(TerrainFadeTracker.isFadeDisabled());
        ShaderSpecializationKey directNoFade = BorealiumShaderOptimizer.captureSpecializationKey();
        assertEquals(ShaderSpecializationKey.FadeMode.NONE, directNoFade.fadeMode());
        assertTrue(directNoFade.shaderDefinesForPass(ShaderSpecializationKey.PassKind.SOLID)
            .contains(BorealiumShaderOptimizer.DEFINE_FADE_NONE));

        // Disabling -Dborealium.terrainFogFadeOpt reverts direct NO_FADE and stock routing cleanly
        BorealiumShaderOptimizer.setTerrainFogFadeOptForTesting(false);
        assertEquals(ShaderSpecializationKey.FadeMode.FOG_FADE,
            BorealiumShaderOptimizer.captureSpecializationKey().fadeMode());
        assertFalse(BorealiumShaderOptimizer.isStockNoFadeRoutingActive());
    }

    // =========================================================================
    // Target #5: Deferred Early-Z Sky
    // =========================================================================

    @Test
    void deferredSkyEligibilityAndCoexistenceGuards() {
        // Default: Overworld + main target -> eligible standalone in both OIT and non-OIT
        DeferredSkyController.setUnsupportedSkyModForTesting(false);
        assertTrue(DeferredSkyController.canDefer(DimensionType.Skybox.OVERWORLD, true, true, false));
        assertTrue(DeferredSkyController.canDefer(DimensionType.Skybox.OVERWORLD, false, true, false));

        // Non-Overworld (End / None) -> never defer
        assertFalse(DeferredSkyController.canDefer(DimensionType.Skybox.END, true, true, false));
        assertFalse(DeferredSkyController.canDefer(DimensionType.Skybox.NONE, true, true, false));

        // Foreign render target (not mainRenderTarget) -> never defer
        assertFalse(DeferredSkyController.canDefer(DimensionType.Skybox.OVERWORLD, true, false, false));

        // Under Polydium: eligible with OIT (mainPass), stands down cleanly without OIT
        assertTrue(DeferredSkyController.canDefer(DimensionType.Skybox.OVERWORLD, true, true, true));
        assertFalse(DeferredSkyController.canDefer(DimensionType.Skybox.OVERWORLD, false, true, true));

        // Unsupported sky mod -> stands down
        DeferredSkyController.setUnsupportedSkyModForTesting(true);
        assertFalse(DeferredSkyController.canDefer(DimensionType.Skybox.OVERWORLD, true, true, false));
        DeferredSkyController.setUnsupportedSkyModForTesting(false);

        // Iris / Vitrail active -> stands down
        ShaderPackCompatGuard.setProbeForTesting(new ShaderPackCompatGuard.Probe() {
            @Override public boolean isIrisLoaded() { return true; }
            @Override public boolean isIrisPackActive() { return true; }
            @Override public boolean isVitrailLoaded() { return false; }
            @Override public boolean isVitrailPackActive() { return false; }
        });
        assertFalse(DeferredSkyController.canDefer(DimensionType.Skybox.OVERWORLD, true, true, false));
        ShaderPackCompatGuard.resetForTesting();

        // -Dborealium.deferredSky=false -> clean A/B disable
        DeferredSkyController.setEnabledForTesting(false);
        assertFalse(DeferredSkyController.canDefer(DimensionType.Skybox.OVERWORLD, true, true, false));
        DeferredSkyController.setEnabledForTesting(true);
        assertTrue(DeferredSkyController.canDefer(DimensionType.Skybox.OVERWORLD, true, true, false));
    }

    @Test
    void deferredSkyClonedPipelineUsesFarPlaneDepthStateAndDefine() {
        RenderPipeline baseSky = RenderPipeline.builder()
            .withLocation(Identifier.fromNamespaceAndPath("minecraft", "pipeline/sky"))
            .withVertexShader(Identifier.fromNamespaceAndPath("minecraft", "core/sky"))
            .withFragmentShader(Identifier.fromNamespaceAndPath("minecraft", "core/sky"))
            .withColorTargetState(0, ColorTargetState.DEFAULT)
            .withDepthStencilState(DepthStencilState.DEFAULT)
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLE_FAN)
            .withVertexBinding(0, DefaultVertexFormat.POSITION)
            .build();

        RenderPipeline farPlane = DeferredSkyController.getOrCreateFarPlanePipeline(baseSky);
        assertNotNull(farPlane);
        assertSame(farPlane, DeferredSkyController.getOrCreateFarPlanePipeline(baseSky), "Must cache cloned pipeline");
        assertEquals(CompareOp.GREATER_THAN_OR_EQUAL, farPlane.getDepthStencilState().depthTest());
        assertFalse(farPlane.getDepthStencilState().writeDepth(), "Deferred sky must not write depth");
        assertTrue(farPlane.getShaderDefines().flags().contains(DeferredSkyShaderPatcher.DEFINE_SKY_FAR_PLANE));
        assertTrue(farPlane.getLocation().getPath().endsWith("_borealium_far"));
        // Verify DirectSwapchain eligibility: single RGBA8_UNORM color target preserved so
        // VulkanRenderPipelineVk2Mixin compiles its BGRA8 inverted-winding twin automatically.
        assertEquals(1, farPlane.getColorTargetStates().size());
        assertEquals(com.mojang.renderpearl.api.GpuFormat.RGBA8_UNORM, farPlane.getColorTargetStates().get(0).format());
        assertEquals(baseSky.isCull(), farPlane.isCull());
    }

    @Test
    void deferredSkyShaderPatcherCompilesAllFourSkyVertexShadersInVulkanAndOpenGl() throws Exception {
        ShaderDefines farPlaneDefines = ShaderDefines.builder()
            .define(DeferredSkyShaderPatcher.DEFINE_SKY_FAR_PLANE)
            .build();

        String[][] fixtures = {
            {
                "minecraft:core/sky",
                """
                #version 330
                layout(std140) uniform Projection { mat4 ProjMat; };
                layout(std140) uniform DynamicTransforms { mat4 ModelViewMat; };
                layout(location = 0) in vec3 Position;
                void main() {
                    gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);
                }
                """
            },
            {
                "minecraft:core/position_color",
                """
                #version 330
                layout(std140) uniform Projection { mat4 ProjMat; };
                layout(std140) uniform DynamicTransforms { mat4 ModelViewMat; };
                layout(location = 0) in vec3 Position;
                layout(location = 1) in vec4 Color;
                out vec4 vertexColor;
                void main() {
                    gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);
                    vertexColor = Color;
                }
                """
            },
            {
                "minecraft:core/stars",
                """
                #version 330
                layout(std140) uniform Projection { mat4 ProjMat; };
                layout(std140) uniform DynamicTransforms { mat4 ModelViewMat; };
                layout(location = 0) in vec3 Position;
                void main() {
                    gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);
                }
                """
            },
            {
                "minecraft:core/position",
                """
                #version 330
                layout(std140) uniform Projection { mat4 ProjMat; };
                layout(std140) uniform DynamicTransforms { mat4 ModelViewMat; };
                layout(location = 0) in vec3 Position;
                void main() {
                    gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);
                }
                """
            },
            {
                "minecraft:core/position_tex",
                """
                #version 330
                layout(std140) uniform Projection { mat4 ProjMat; };
                layout(std140) uniform DynamicTransforms { mat4 ModelViewMat; };
                layout(location = 0) in vec3 Position;
                layout(location = 1) in vec2 UV0;
                out vec2 texCoord0;
                void main() {
                    gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);
                    texCoord0 = UV0;
                }
                """
            }
        };

        for (String[] f : fixtures) {
            String name = f[0];
            String src = f[1];

            // Without DEFINE_SKY_FAR_PLANE, shared shaders (position_color, position, position_tex) MUST stay untouched!
            assertEquals(src, DeferredSkyShaderPatcher.patchVertexShader(name, ShaderType.VERTEX, src, ShaderDefines.EMPTY));
            assertEquals(src, DeferredSkyShaderPatcher.patchVertexShader(name, ShaderType.FRAGMENT, src, farPlaneDefines));

            String patched = DeferredSkyShaderPatcher.patchVertexShader(name, ShaderType.VERTEX, src, farPlaneDefines);
            assertNotEquals(src, patched, "Expected sky shader patch on " + name);
            assertTrue(patched.contains("RENDERPEARL_DEPTH_IS_ZERO_TO_ONE"));
            assertTrue(patched.contains("gl_Position.z = 0.0;"));
            assertTrue(patched.contains("gl_Position.z = -gl_Position.w;"));

            // Also verify Shader2PipelineCoordinator routes it cleanly even if P2 shader bit is on/off
            String viaCoordinator = Shader2PipelineCoordinator.transformShader(name, src, ShaderType.VERTEX, farPlaneDefines);
            assertEquals(patched, viaCoordinator);

            String slug = name.replace(':', '_').replace('/', '_');
            Path vsSrc = tempDir.resolve(slug + ".vert");
            Files.writeString(vsSrc, patched, StandardCharsets.UTF_8);

            // Compile Vulkan reverse-Z [0,1] (RENDERPEARL_DEPTH_IS_ZERO_TO_ONE)
            Path vkSpv = tempDir.resolve(slug + "_vk.spv");
            runCmd(buildGlslcCmd(
                ShaderDefines.builder()
                    .define(DeferredSkyShaderPatcher.DEFINE_SKY_FAR_PLANE)
                    .define("RENDERPEARL_DEPTH_IS_ZERO_TO_ONE")
                    .build(),
                vsSrc, vkSpv
            ));
            runCmd(List.of("spirv-val", "--target-env", "vulkan1.2", vkSpv.toString()));

            // Compile OpenGL [-1,1] (without RENDERPEARL_DEPTH_IS_ZERO_TO_ONE)
            Path glSpv = tempDir.resolve(slug + "_gl.spv");
            runCmd(buildGlslcCmd(farPlaneDefines, vsSrc, glSpv));
            runCmd(List.of("spirv-val", "--target-env", "vulkan1.2", glSpv.toString()));
        }
    }

    // =========================================================================
    // Target #4: u_RegionTable[256] UBO + gl_BaseInstance
    // =========================================================================

    @Test
    void regionTableConfigGatingAndExtendedBindGroupLayout() {
        RegionTableConfig.setDeviceSupportedForTesting(true);
        // Default must be false (opt-in only via -Dborealium.regionTableUbo=true)
        assertFalse(RegionTableConfig.isSyspropEnabled());
        assertFalse(RegionTableConfig.isActiveForPipeline());

        // Explicit opt-in enables cleanly, and false disables cleanly
        RegionTableConfig.setEnabledForTesting(true);
        assertTrue(RegionTableConfig.isActiveForPipeline());
        RegionTableConfig.setEnabledForTesting(false);
        assertFalse(RegionTableConfig.isActiveForPipeline());
        RegionTableConfig.setEnabledForTesting(true);
        assertTrue(RegionTableConfig.isActiveForPipeline());

        // Missing Vulkan / shaderDrawParameters disables cleanly
        RegionTableConfig.setDeviceSupportedForTesting(false);
        assertFalse(RegionTableConfig.isActiveForPipeline());
        RegionTableConfig.setDeviceSupportedForTesting(true);

        // Iris active disables cleanly
        ShaderPackCompatGuard.setProbeForTesting(new ShaderPackCompatGuard.Probe() {
            @Override public boolean isIrisLoaded() { return true; }
            @Override public boolean isIrisPackActive() { return true; }
            @Override public boolean isVitrailLoaded() { return false; }
            @Override public boolean isVitrailPackActive() { return false; }
        });
        assertFalse(RegionTableConfig.isActiveForPipeline());
        ShaderPackCompatGuard.resetForTesting();
        assertTrue(RegionTableConfig.isActiveForPipeline());

        // Verify extendedBindGroupLayout has all 4 uniforms including u_RegionTable
        BindGroupLayout layout = RegionTableUbo.extendedBindGroupLayout();
        assertNotNull(layout);
        assertSame(layout, RegionTableUbo.extendedBindGroupLayout());
        assertEquals(4, layout.uniforms().size());
        assertTrue(layout.uniforms().stream().anyMatch(u -> RegionTableUbo.UNIFORM_NAME.equals(u.name())));
    }

    @Test
    void regionTableEntryPackingAndIndirectFirstInstancePatchingAreBitExact() {
        ByteBuffer ubo = MemoryUtil.memAlloc(RegionTableUbo.SLICE_BYTES);
        ByteBuffer indirect = MemoryUtil.memAlloc(16 * RegionTableUbo.VK_INDIRECT_CMD_SIZE);
        try {
            long uboAddr = MemoryUtil.memAddress(ubo);
            // Write all 256 slots including negative coordinates, high elapsedMs, and high regionIds
            for (int slot = 0; slot < RegionTableUbo.MAX_REGIONS_PER_SLICE; slot++) {
                float ox = (slot - 128) * 128.0f + 0.25f;
                float oy = (slot % 7 - 3) * 64.0f - 0.5f;
                float oz = (255 - slot) * 128.0f + 0.75f;
                int elapsedMs = 10_000 + slot * 37;
                int regionId = slot * 3 + 1;
                RegionTableUbo.writeEntry(uboAddr, slot, ox, oy, oz, elapsedMs, regionId);
            }
            for (int slot = 0; slot < RegionTableUbo.MAX_REGIONS_PER_SLICE; slot++) {
                long addr = uboAddr + (long) slot * RegionTableUbo.ENTRY_STRIDE_BYTES;
                assertEquals((slot - 128) * 128.0f + 0.25f, MemoryUtil.memGetFloat(addr));
                assertEquals((slot % 7 - 3) * 64.0f - 0.5f, MemoryUtil.memGetFloat(addr + 4L));
                assertEquals((255 - slot) * 128.0f + 0.75f, MemoryUtil.memGetFloat(addr + 8L));
                assertEquals(0.0f, MemoryUtil.memGetFloat(addr + 12L));
                assertEquals(10_000 + slot * 37, MemoryUtil.memGetInt(addr + 16L));
                assertEquals(slot * 3 + 1, MemoryUtil.memGetInt(addr + 20L));
                assertEquals(0, MemoryUtil.memGetInt(addr + 24L));
                assertEquals(0, MemoryUtil.memGetInt(addr + 28L));
            }

            // Populate 16 VkDrawIndexedIndirectCommand entries and patch a middle slice [4..9]
            long indAddr = MemoryUtil.memAddress(indirect);
            for (int i = 0; i < 16; i++) {
                long cmd = indAddr + (long) i * RegionTableUbo.VK_INDIRECT_CMD_SIZE;
                MemoryUtil.memPutInt(cmd, 36 + i);          // indexCount
                MemoryUtil.memPutInt(cmd + 4L, 1);          // instanceCount
                MemoryUtil.memPutInt(cmd + 8L, i * 6);      // firstIndex
                MemoryUtil.memPutInt(cmd + 12L, i * 4);     // vertexOffset
                MemoryUtil.memPutInt(cmd + 16L, 0);         // firstInstance
            }
            RegionTableUbo.patchIndirectFirstInstance(
                indAddr,
                4L * RegionTableUbo.VK_INDIRECT_CMD_SIZE,
                6,
                42
            );
            for (int i = 0; i < 16; i++) {
                long cmd = indAddr + (long) i * RegionTableUbo.VK_INDIRECT_CMD_SIZE;
                assertEquals(36 + i, MemoryUtil.memGetInt(cmd), "indexCount must stay untouched");
                assertEquals(1, MemoryUtil.memGetInt(cmd + 4L), "instanceCount must stay untouched");
                assertEquals(i * 6, MemoryUtil.memGetInt(cmd + 8L), "firstIndex must stay untouched");
                assertEquals(i * 4, MemoryUtil.memGetInt(cmd + 12L), "vertexOffset must stay untouched");
                int expectedFirstInst = (i >= 4 && i < 10) ? 42 : 0;
                assertEquals(expectedFirstInst, MemoryUtil.memGetInt(cmd + 16L), "firstInstance mismatch at cmd " + i);
            }
        } finally {
            MemoryUtil.memFree(ubo);
            MemoryUtil.memFree(indirect);
        }
    }

    // --- Helpers ---

    private static List<String> buildGlslcCmd(ShaderDefines defines, Path src, Path outSpv) {
        List<String> cmd = new ArrayList<>();
        cmd.add("glslc");
        cmd.add("--target-env=vulkan1.2");
        cmd.add("-fauto-bind-uniforms");
        cmd.add("-fauto-map-locations");
        cmd.add("-Werror");
        cmd.add("-g");
        cmd.add("-O0");
        for (String flag : defines.flags()) {
            if ("VULKAN".equals(flag)) {
                continue; // glslc --target-env=vulkan1.2 predefines VULKAN=100
            }
            cmd.add("-D" + flag);
        }
        defines.values().forEach((k, v) -> cmd.add("-D" + k + "=" + v));
        cmd.add(src.toString());
        cmd.add("-o");
        cmd.add(outSpv.toString());
        return cmd;
    }

    private static String runCmd(List<String> cmd) throws IOException, InterruptedException {
        Process proc = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int rc = proc.waitFor();
        assertEquals(0, rc, "Command failed (" + String.join(" ", cmd) + "):\n" + output);
        return output;
    }

    private static String resolveIncludes(String source) throws IOException {
        Matcher m = NAMESPACED_INCLUDE.matcher(source);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String ns = m.group(1);
            String path = m.group(2);
            String inc = loadInclude(ns, path);
            m.appendReplacement(sb, Matcher.quoteReplacement(resolveIncludes(inc)));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String loadInclude(String ns, String path) throws IOException {
        if ("minecraft".equals(ns) && "oit.glsl".equals(path)) {
            return "#ifdef OIT_ACCUMULATE\nvec4 sampleColorForAccumulation(vec4 c) { return c; }\n#endif\n"
                + "#ifdef OIT_ALPHA_ONLY\nvoid executeAlphaOnlyPhase(float z, float a) {}\n#endif\n";
        }
        return readClasspathText("/assets/" + ns + "/shaders/include/" + path);
    }

    private static String readClasspathText(String resourcePath) throws IOException {
        try (InputStream is = Wave6cShaderSkyRegionTableTest.class.getResourceAsStream(resourcePath)) {
            assertNotNull(is, "Missing classpath resource: " + resourcePath);
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
