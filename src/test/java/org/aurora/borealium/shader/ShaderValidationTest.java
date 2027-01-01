package org.aurora.borealium.shader;

import com.mojang.renderpearl.api.pipeline.ShaderType;
import net.minecraft.client.renderer.ShaderDefines;
import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.shader2.ShaderPackCompatGuard;
import org.aurora.borealium.shader2.TerrainFp16Optimizer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

final class ShaderValidationTest {
    private static final Pattern NAMESPACED_INCLUDE =
        Pattern.compile("^\\s*#include\\s+<([a-z0-9_.-]+):([^>]+)>\\s*$", Pattern.MULTILINE);

    private static final Pattern DISCARD_INSTR =
        Pattern.compile("\\b(OpKill|OpDemoteToHelperInvocation)\\b");

    private static final Pattern IMAGE_SAMPLE_INSTR =
        Pattern.compile("\\bOpImageSample\\w+\\b");

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        BorealiumMetrics.INSTANCE.setIrisShaderPackActive(false);
        ShaderPackCompatGuard.resetForTesting();
        BorealiumShaderOptimizer.resetForTesting();
    }

    @AfterEach
    void tearDown() {
        BorealiumMetrics.INSTANCE.setIrisShaderPackActive(false);
        ShaderPackCompatGuard.resetForTesting();
        BorealiumShaderOptimizer.resetForTesting();
    }

    @Test
    void validateAllTrack2V3VariantsAcrossGlslcGlslangVulkanAndOpenGl() throws Exception {
        String rawVsh = readClasspathText("/assets/sodium/shaders/blocks/block_layer_opaque.vsh");
        String rawFsh = readClasspathText("/assets/sodium/shaders/blocks/block_layer_opaque.fsh");

        String sgvkVsh = applySgVulkaniteVshPatch(rawVsh);
        String sgvkFsh = applySgVulkaniteFshPatch(rawFsh);
        String greedyVsh = applyGreedyMeshingVshPatch(rawVsh);
        String greedyFsh = applyGreedyMeshingFshPatch(rawFsh);
        String combinedVsh = applySgVulkaniteVshPatch(greedyVsh);
        String combinedFsh = applySgVulkaniteFshPatch(greedyFsh);

        List<ShaderVariant> variants = List.of(
            new ShaderVariant(
                "00_Vanilla_SOLID", rawVsh, rawFsh,
                false, false, false, true, true, false, false,
                v3Builder()
                    .define(BorealiumShaderOptimizer.DEFINE_FADE_FOG)
                    .define(BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST)
                    .define(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY)
                    .build()
            ),
            new ShaderVariant(
                "01_CUTOUT_05", rawVsh, rawFsh,
                true, false, false, false, true, false, false,
                v3Builder()
                    .define("ALPHA_CUTOUT", 0.5f)
                    .define(BorealiumShaderOptimizer.DEFINE_FADE_FOG)
                    .define(BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST)
                    .define(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY)
                    .build()
            ),
            new ShaderVariant(
                "02_CUTOUT_01_BAYER", combinedVsh, combinedFsh,
                true, true, true, false, false, false, false,
                v3Builder()
                    .define("ALPHA_CUTOUT", 0.1f)
                    .define(BorealiumShaderOptimizer.DEFINE_FADE_BAYER)
                    .define(BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST)
                    .define(BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED)
                    .build()
            ),
            new ShaderVariant(
                "03_TRANSLUCENT", rawVsh, rawFsh,
                true, false, false, false, true, false, false,
                v3Builder()
                    .define("ALPHA_CUTOUT", 0.01f)
                    .define(BorealiumShaderOptimizer.DEFINE_FADE_FOG)
                    .define(BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST)
                    .define(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY)
                    .build()
            ),
            new ShaderVariant(
                "04_OIT_DEPTH_BOUNDS", rawVsh, rawFsh,
                true, false, false, false, true, false, false,
                oitDefines("OIT_DEPTH_BOUNDS", true, BorealiumShaderOptimizer.DEFINE_FADE_FOG)
            ),
            new ShaderVariant(
                "05_OIT_TRANSMITTANCE", sgvkVsh, sgvkFsh,
                true, false, false, false, true, false, false,
                oitDefines("OIT_TRANSMITTANCE", true, BorealiumShaderOptimizer.DEFINE_FADE_BAYER)
            ),
            new ShaderVariant(
                "06_OIT_ACCUMULATE", rawVsh, rawFsh,
                true, false, false, false, true, false, false,
                oitDefines("OIT_ACCUMULATE", false, BorealiumShaderOptimizer.DEFINE_FADE_FOG)
            ),
            new ShaderVariant(
                "07_SGVK_FADE", sgvkVsh, sgvkFsh,
                true, true, false, true, true, false, false,
                v3Builder()
                    .define(BorealiumShaderOptimizer.DEFINE_FADE_BAYER)
                    .define(BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST)
                    .define(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY)
                    .build()
            ),
            new ShaderVariant(
                "08_SGVK_NO_FADE", sgvkVsh, sgvkFsh,
                false, false, false, true, true, false, false,
                v3Builder()
                    .define(BorealiumShaderOptimizer.DEFINE_FADE_NONE)
                    .define(BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST)
                    .define(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY)
                    .build()
            ),
            new ShaderVariant(
                "09_SGVK_GM_FADE", combinedVsh, combinedFsh,
                true, true, true, true, false, false, false,
                v3Builder()
                    .define(BorealiumShaderOptimizer.DEFINE_FADE_BAYER)
                    .define(BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST)
                    .define(BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED)
                    .build()
            ),
            new ShaderVariant(
                "10_SGVK_GM_NO_FADE", combinedVsh, combinedFsh,
                false, false, true, true, false, false, false,
                v3Builder()
                    .define(BorealiumShaderOptimizer.DEFINE_FADE_NONE)
                    .define(BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST)
                    .define(BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED)
                    .build()
            ),
            new ShaderVariant(
                "11_SGVK_GM_NO_FADE_EXACT", combinedVsh, combinedFsh,
                false, false, true, true, false, false, false,
                v3Builder()
                    .define(BorealiumShaderOptimizer.DEFINE_FADE_NONE)
                    .define(BorealiumShaderOptimizer.DEFINE_EXACT_NEAREST)
                    .define(BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED)
                    .build()
            ),
            new ShaderVariant(
                "12_SGVK_GM_CUTOUT_NO_FADE", combinedVsh, combinedFsh,
                true, false, true, false, false, false, false,
                v3Builder()
                    .define("ALPHA_CUTOUT", 0.1f)
                    .define(BorealiumShaderOptimizer.DEFINE_FADE_NONE)
                    .define(BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST)
                    .define(BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED)
                    .build()
            ),
            new ShaderVariant(
                "13_GM_ONLY", greedyVsh, greedyFsh,
                false, false, true, true, false, false, false,
                v3Builder()
                    .define(BorealiumShaderOptimizer.DEFINE_FADE_FOG)
                    .define(BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST)
                    .define(BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED)
                    .build()
            ),
            new ShaderVariant(
                "14_VANILLA_ONLY_NO_FADE", rawVsh, rawFsh,
                false, false, false, true, true, false, false,
                v3Builder()
                    .define(BorealiumShaderOptimizer.DEFINE_FADE_NONE)
                    .define(BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST)
                    .define(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY)
                    .build()
            ),
            new ShaderVariant(
                "15_RGSS_EARLY_OUT", rawVsh, rawFsh,
                false, false, false, true, false, true, false,
                v3Builder()
                    .define(BorealiumShaderOptimizer.DEFINE_FADE_NONE)
                    .define(BorealiumShaderOptimizer.DEFINE_USE_RGSS)
                    .define(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY)
                    .build()
            ),
            new ShaderVariant(
                "16_PER_VERTEX_FOG", combinedVsh, combinedFsh,
                false, false, true, true, false, false, true,
                v3Builder()
                    .define(BorealiumShaderOptimizer.DEFINE_FADE_NONE)
                    .define(BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST)
                    .define(BorealiumShaderOptimizer.DEFINE_FOG_PER_VERTEX)
                    .define(BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED)
                    .build()
            ),
            new ShaderVariant(
                "17_FOG_DISABLED", rawVsh, rawFsh,
                false, false, false, true, true, false, false,
                v3Builder()
                    .define(BorealiumShaderOptimizer.DEFINE_FADE_NONE)
                    .define(BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST)
                    .define(BorealiumShaderOptimizer.DEFINE_FOG_DISABLED)
                    .define(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY)
                    .build()
            ),
            new ShaderVariant(
                "18_EXACT_NEAREST_VANILLA", rawVsh, rawFsh,
                false, false, false, true, false, false, false,
                v3Builder()
                    .define("USE_SPHERICAL_FOG")
                    .define(BorealiumShaderOptimizer.DEFINE_FADE_NONE)
                    .define(BorealiumShaderOptimizer.DEFINE_EXACT_NEAREST)
                    .define(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY)
                    .build()
            )
        );

        for (ShaderVariant v : variants) {
            Path vDir = Files.createDirectories(tempDir.resolve(v.name()));
            String xformVsh = resolveIncludes(
                BorealiumShaderTransformer.transform(
                    BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, v.srcVsh(), ShaderType.VERTEX, v.defines()
                )
            );
            String xformFsh = resolveIncludes(
                BorealiumShaderTransformer.transform(
                    BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, v.srcFsh(), ShaderType.FRAGMENT, v.defines()
                )
            );

            boolean isOit = v.defines().flags().contains("OIT")
                || v.defines().flags().contains("OIT_ALPHA_ONLY")
                || v.defines().flags().contains("OIT_ACCUMULATE");
            assertNotEquals(v.srcVsh(), xformVsh, v.name() + " VS must transform");
            assertNotEquals(v.srcFsh(), xformFsh, v.name() + " FS must transform");
            assertFalse(xformFsh.contains("early_fragment_tests"), v.name() + ": GLSL must never contain early_fragment_tests");
            assertFalse(xformVsh.contains("float16_t"), v.name() + ": VS must never contain float16_t");
            assertFalse(xformFsh.contains("float16_t"), v.name() + ": FS must never contain float16_t");
            assertTrue(xformVsh.contains("mediump"), v.name() + ": V3 VS must emit guarded mediump color IO");
            assertTrue(xformFsh.contains("mediump"), v.name() + ": V3 FS must emit guarded mediump color IO");

            Path vertPath = Files.writeString(vDir.resolve("terrain.vert"), xformVsh);
            Path fragPath = Files.writeString(vDir.resolve("terrain.frag"), xformFsh);

            // 1. Vulkan SPIR-V via shaderc glslc --target-env=vulkan1.2 -DVULKAN -Werror (BOTH VS & FS!)
            Path glslcVertSpv = vDir.resolve("terrain.glslc.vert.spv");
            Path glslcFragSpv = vDir.resolve("terrain.glslc.frag.spv");
            runCompiler(v.name() + " [glslc-vert]", buildGlslcCmd(v.defines(), vertPath, glslcVertSpv));
            runValidator(v.name() + " [glslc-vert]", true, glslcVertSpv);
            runCompiler(v.name() + " [glslc-frag]", buildGlslcCmd(v.defines(), fragPath, glslcFragSpv));
            runValidator(v.name() + " [glslc-frag]", true, glslcFragSpv);

            // 2. Vulkan SPIR-V via glslangValidator -V -DVULKAN
            Path vkVertSpv = vDir.resolve("terrain.vk.vert.spv");
            Path vkFragSpv = vDir.resolve("terrain.vk.frag.spv");
            runCompiler(v.name() + " [vk-vert]", buildGlslangCmd(true, v.defines(), vertPath, vkVertSpv));
            runValidator(v.name() + " [vk-vert]", true, vkVertSpv);
            runCompiler(v.name() + " [vk-frag]", buildGlslangCmd(true, v.defines(), fragPath, vkFragSpv));
            runValidator(v.name() + " [vk-frag]", true, vkFragSpv);

            // 3. OpenGL SPIR-V via glslangValidator -G
            Path glVertSpv = vDir.resolve("terrain.gl.vert.spv");
            Path glFragSpv = vDir.resolve("terrain.gl.frag.spv");
            runCompiler(v.name() + " [gl-vert]", buildGlslangCmd(false, v.defines(), vertPath, glVertSpv));
            runValidator(v.name() + " [gl-vert]", false, glVertSpv);
            runCompiler(v.name() + " [gl-frag]", buildGlslangCmd(false, v.defines(), fragPath, glFragSpv));
            runValidator(v.name() + " [gl-frag]", false, glFragSpv);

            // 4. Disassemble Vulkan VS & FS SPIR-V and assert AGX3B structural invariants
            String vertDis = runCommandExpectSuccess(
                v.name() + " [spirv-dis-vert]",
                List.of("spirv-dis", "--no-color", vkVertSpv.toString())
            );
            String fragDis = runCommandExpectSuccess(
                v.name() + " [spirv-dis-frag]",
                List.of("spirv-dis", "--no-color", vkFragSpv.toString())
            );

            // INVARIANT 1: NEVER emit EarlyFragmentTests or Float16 on V3 GLSL stage;
            // RelaxedPrecision appears ONLY on matched non-OIT color/fog IO (v_Color, v_FogFactor, fragColor)
            // and NEVER on OIT or positions/UVs/distances/greedy metadata.
            assertFalse(fragDis.contains("EarlyFragmentTests"), v.name() + ": EarlyFragmentTests forbidden on terrain");
            assertFalse(vertDis.contains("Float16"), v.name() + ": VS must not use Float16");
            assertFalse(fragDis.contains("Float16"), v.name() + ": FS must not use Float16");
            assertFalse(vertDis.contains("StorageInputOutput16"), v.name() + ": VS must never require StorageInputOutput16");
            assertFalse(fragDis.contains("StorageInputOutput16"), v.name() + ": FS must never require StorageInputOutput16");
            if (isOit) {
                assertFalse(vertDis.contains("RelaxedPrecision"), v.name() + ": OIT VS must not use RelaxedPrecision");
                assertFalse(fragDis.contains("RelaxedPrecision"), v.name() + ": OIT FS must not use RelaxedPrecision");
            } else {
                assertTrue(hasVarDecoration(vertDis, "v_Color", "RelaxedPrecision"), v.name() + ": non-OIT VS v_Color must carry RelaxedPrecision");
                assertTrue(hasVarDecoration(fragDis, "v_Color", "RelaxedPrecision"), v.name() + ": non-OIT FS v_Color must carry RelaxedPrecision");
                assertTrue(hasVarDecoration(fragDis, "fragColor", "RelaxedPrecision"), v.name() + ": non-OIT FS fragColor must carry RelaxedPrecision");
                assertFalse(hasVarDecoration(vertDis, "v_UVorLocal", "RelaxedPrecision"), v.name() + ": VS v_UVorLocal must stay highp");
                assertFalse(hasVarDecoration(fragDis, "v_UVorLocal", "RelaxedPrecision"), v.name() + ": FS v_UVorLocal must stay highp");
                assertFalse(hasVarDecoration(vertDis, "v_FragDistance", "RelaxedPrecision"), v.name() + ": VS v_FragDistance must stay highp");
                assertFalse(hasVarDecoration(fragDis, "v_FragDistance", "RelaxedPrecision"), v.name() + ": FS v_FragDistance must stay highp");
                if (v.expectPerVertexFog()) {
                    assertTrue(hasVarDecoration(vertDis, "v_FogFactor", "RelaxedPrecision"), v.name() + ": PER_VERTEX VS v_FogFactor must carry RelaxedPrecision");
                    assertTrue(hasVarDecoration(fragDis, "v_FogFactor", "RelaxedPrecision"), v.name() + ": PER_VERTEX FS v_FogFactor must carry RelaxedPrecision");
                }
            }

            // INVARIANT 2: NO_FADE solid FS has ZERO OpKill / OpDemoteToHelperInvocation (restores TBDR HSR)
            boolean hasDiscard = DISCARD_INSTR.matcher(fragDis).find();
            assertEquals(v.expectDiscard(), hasDiscard, v.name() + ": unexpected discard/kill presence in SPIR-V");

            // INVARIANT 3: FADE_BAYER discards BEFORE first OpImageSample*
            if (v.expectBayerBeforeTexture()) {
                Matcher dm = DISCARD_INSTR.matcher(fragDis);
                Matcher sm = IMAGE_SAMPLE_INSTR.matcher(fragDis);
                assertTrue(dm.find(), v.name() + ": expected OpKill/OpDemoteToHelperInvocation");
                assertTrue(sm.find(), v.name() + ": expected OpImageSample*");
                assertTrue(
                    dm.start() < sm.start(),
                    v.name() + ": Bayer discard MUST execute BEFORE first OpImageSample*"
                );
            }

            // INVARIANT 4: Greedy packing strips v_BlockPos & v_GreedyFaceId; VANILLA_ONLY omits v_PackedOrigin
            assertFalse(vertDis.contains("\"v_BlockPos\""), v.name() + ": VS must strip v_BlockPos");
            assertFalse(fragDis.contains("\"v_BlockPos\""), v.name() + ": FS must strip v_BlockPos");
            assertFalse(vertDis.contains("\"v_GreedyFaceId\""), v.name() + ": VS must strip v_GreedyFaceId");
            assertFalse(fragDis.contains("\"v_GreedyFaceId\""), v.name() + ": FS must strip v_GreedyFaceId");
            assertEquals(v.expectPackedOrigin(), vertDis.contains("\"v_PackedOrigin\""), v.name() + ": VS v_PackedOrigin mismatch");
            assertEquals(v.expectPackedOrigin(), fragDis.contains("\"v_PackedOrigin\""), v.name() + ": FS v_PackedOrigin mismatch");

            // INVARIANT 5: SOLID packs v_Color as vec3; CUTOUT/TRANSLUCENT/OIT preserves vec4
            if (v.expectVec3Color()) {
                assertTrue(isVarOfType(vertDis, "v_Color", "%_ptr_Output_v3float"), v.name() + ": SOLID VS v_Color must be vec3");
                assertTrue(isVarOfType(fragDis, "v_Color", "%_ptr_Input_v3float"), v.name() + ": SOLID FS v_Color must be vec3");
            } else {
                assertTrue(isVarOfType(vertDis, "v_Color", "%_ptr_Output_v4float"), v.name() + ": non-solid VS v_Color must be vec4");
                assertTrue(isVarOfType(fragDis, "v_Color", "%_ptr_Input_v4float"), v.name() + ": non-solid FS v_Color must be vec4");
            }

            // INVARIANT 6: HW_FAST vanilla strips derivatives & RGSS Log2; RGSS retains Log2
            if (v.expectNoDerivatives()) {
                assertFalse(fragDis.contains("OpDPdx"), v.name() + ": HW_FAST vanilla should strip OpDPdx");
                assertFalse(fragDis.contains("OpDPdy"), v.name() + ": HW_FAST vanilla should strip OpDPdy");
                assertFalse(fragDis.contains("Log2"), v.name() + ": HW_FAST should strip RGSS Log2");
            }
            if (v.expectRgssLog2()) {
                assertTrue(fragDis.contains("Log2"), v.name() + ": RGSS mode must retain Log2");
                assertTrue(xformFsh.contains("if (maxTexelSize2 <= minPixelSize2)"), v.name() + ": RGSS must include squared close-up early-out");
                assertTrue(xformFsh.contains("if (maxTexelSize2 >= 4.0 * minPixelSize2)"), v.name() + ": RGSS must include squared far-side early-out");
            }
            if (v.expectPerVertexFog()) {
                assertTrue(vertDis.contains("\"v_FogFactor\""), v.name() + ": PER_VERTEX VS must emit v_FogFactor");
                assertTrue(fragDis.contains("\"v_FogFactor\""), v.name() + ": PER_VERTEX FS must read v_FogFactor");
            }

            // INVARIANT 7: every non-OIT variant reaches TerrainFp16Optimizer cleanly with zero %v2half
            if (!v.defines().flags().contains("OIT") && !v.defines().flags().contains("OIT_ALPHA_ONLY")) {
                assertFp16RewriteCompiles(v.name(), v.srcFsh(), v.defines(), vDir);
            }
        }
    }

    @Test
    void bothSodium092And094ShaderLayoutsTransformAndCompileCleanly() throws Exception {
        String rawVsh = readClasspathText("/assets/sodium/shaders/blocks/block_layer_opaque.vsh");
        String rawFsh = readClasspathText("/assets/sodium/shaders/blocks/block_layer_opaque.fsh");
        boolean classpathIs094 = rawFsh.contains("layout(location = 3) in float v_fadeFactor;");

        String rawVsh092 = classpathIs094
            ? rawVsh
                .replace(
                    "layout(location = 2) out vec2 v_FragDistance;\nlayout(location = 3) out float v_fadeFactor;",
                    "#ifdef USE_FOG\nlayout(location = 2) out vec2 v_FragDistance;\nlayout(location = 3) out float fadeFactor;\n#endif"
                )
                .replace("vec3 position = (_vert_position + translation) - u_CameraOffset;", "vec3 position = _vert_position + translation;")
                .replace("v_fadeFactor = ", "fadeFactor = ")
            : rawVsh;
        String rawFsh092 = classpathIs094
            ? rawFsh
                .replace("layout(location = 3) in float v_fadeFactor;", "layout(location = 3) in float fadeFactor;")
                .replace("float factor = v_fadeFactor;", "float factor = fadeFactor;")
            : rawFsh;

        String rawVsh094 = classpathIs094
            ? rawVsh
            : rawVsh
                .replace(
                    "#ifdef USE_FOG\nlayout(location = 2) out vec2 v_FragDistance;\nlayout(location = 3) out float fadeFactor;\n#endif",
                    "layout(location = 2) out vec2 v_FragDistance;\nlayout(location = 3) out float v_fadeFactor;"
                )
                .replace("fadeFactor = ", "v_fadeFactor = ");
        String rawFsh094 = classpathIs094
            ? rawFsh
            : rawFsh
                .replace("layout(location = 3) in float fadeFactor;", "layout(location = 3) in float v_fadeFactor;")
                .replace("float factor = fadeFactor;", "float factor = v_fadeFactor;");

        ShaderDefines defines = v3Builder()
            .define(BorealiumShaderOptimizer.DEFINE_FADE_NONE)
            .define(BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST)
            .define(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY)
            .build();

        String xformVsh092 = BorealiumShaderTransformer.transform(
            BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, rawVsh092, ShaderType.VERTEX, defines
        );
        String xformFsh092 = BorealiumShaderTransformer.transform(
            BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, rawFsh092, ShaderType.FRAGMENT, defines
        );
        String xformVsh094 = BorealiumShaderTransformer.transform(
            BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, rawVsh094, ShaderType.VERTEX, defines
        );
        String xformFsh094 = BorealiumShaderTransformer.transform(
            BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, rawFsh094, ShaderType.FRAGMENT, defines
        );

        assertNotEquals(rawVsh092, xformVsh092, "0.9.2 VS must transform");
        assertNotEquals(rawFsh092, xformFsh092, "0.9.2 FS must transform");
        assertNotEquals(rawVsh094, xformVsh094, "0.9.4 VS must transform");
        assertNotEquals(rawFsh094, xformFsh094, "0.9.4 FS must transform");
        assertFalse(xformFsh092.contains("#define BOREALIUM_ALWAYS_FOG 1"), "0.9.2 FS respects USE_FOG");
        assertTrue(xformFsh094.contains("#define BOREALIUM_ALWAYS_FOG 1"), "0.9.4 FS enables always-on fog");
        assertFalse(xformVsh092.contains("u_CameraOffset"), "0.9.2 VS must not reference u_CameraOffset");

        // Compile both 0.9.2 and 0.9.4 pairs through glslc -Werror + spirv-val
        for (String[] pair : new String[][] {
            { "sodium-092", xformVsh092, xformFsh092 },
            { "sodium-094", xformVsh094, xformFsh094 }
        }) {
            Path dir = Files.createDirectories(tempDir.resolve(pair[0]));
            Path vert = Files.writeString(dir.resolve("terrain.vert"), resolveIncludes(pair[1]));
            Path frag = Files.writeString(dir.resolve("terrain.frag"), resolveIncludes(pair[2]));
            Path vertSpv = dir.resolve("terrain.vert.spv");
            Path fragSpv = dir.resolve("terrain.frag.spv");
            runCompiler(pair[0] + " [glslc-vert]", buildGlslcCmd(defines, vert, vertSpv));
            runValidator(pair[0] + " [glslc-vert]", true, vertSpv);
            runCompiler(pair[0] + " [glslc-frag]", buildGlslcCmd(defines, frag, fragSpv));
            runValidator(pair[0] + " [glslc-frag]", true, fragSpv);
        }
    }

    @Test
    void companionModCustomFragmentMainCompilesAndMatchesV3VertexInterface() throws Exception {
        String rawVsh = readClasspathText("/assets/sodium/shaders/blocks/block_layer_opaque.vsh");
        String rawFsh = readClasspathText("/assets/sodium/shaders/blocks/block_layer_opaque.fsh");
        ShaderDefines defines = v3Builder()
            .define(BorealiumShaderOptimizer.DEFINE_FADE_NONE)
            .define(BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST)
            .define(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY)
            .build();

        String xformVsh = resolveIncludes(
            BorealiumShaderTransformer.transform(
                BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, rawVsh, ShaderType.VERTEX, defines
            )
        );

        // Case 1: custom UV-wrapped ternary inside void main()
        String wrappedFsh = rawFsh.replace(
            "    vec4 color = u_UseRGSS ? sampleRGSS(u_BlockTex, v_TexCoord, u_TexelSize) : sampleNearest(u_BlockTex, v_TexCoord, u_TexelSize);",
            "    vec2 wrappedUv = fract(v_TexCoord);\n" +
            "    vec4 color = u_UseRGSS ? sampleRGSS(u_BlockTex, wrappedUv, u_TexelSize) : sampleNearest(u_BlockTex, wrappedUv, u_TexelSize);"
        );
        String xformWrapped = resolveIncludes(
            BorealiumShaderTransformer.transform(
                BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, wrappedFsh, ShaderType.FRAGMENT, defines
            )
        );
        assertTrue(xformWrapped.contains("texture(u_BlockTex, wrappedUv)"));
        assertFalse(xformWrapped.contains("early_fragment_tests"));

        // Case 2: custom direct sampleNearest call inside void main()
        String customFsh = rawFsh.replace(
            "    vec4 color = u_UseRGSS ? sampleRGSS(u_BlockTex, v_TexCoord, u_TexelSize) : sampleNearest(u_BlockTex, v_TexCoord, u_TexelSize);",
            "    vec4 color = sampleNearest(u_BlockTex, fract(v_TexCoord), u_TexelSize);"
        );
        String xformCustom = resolveIncludes(
            BorealiumShaderTransformer.transform(
                BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, customFsh, ShaderType.FRAGMENT, defines
            )
        );
        assertTrue(xformCustom.contains("borealiumBranchlessFog("));
        assertFalse(xformCustom.contains("early_fragment_tests"));

        for (String[] c : new String[][] {
            { "companion-wrapped", xformWrapped },
            { "companion-custom", xformCustom }
        }) {
            Path dir = Files.createDirectories(tempDir.resolve(c[0]));
            Path vert = Files.writeString(dir.resolve("terrain.vert"), xformVsh);
            Path frag = Files.writeString(dir.resolve("terrain.frag"), c[1]);
            Path vertSpv = dir.resolve("terrain.glslc.vert.spv");
            Path fragSpv = dir.resolve("terrain.glslc.frag.spv");
            Path glFragSpv = dir.resolve("terrain.gl.frag.spv");
            runCompiler(c[0] + " [glslc-vert]", buildGlslcCmd(defines, vert, vertSpv));
            runValidator(c[0] + " [glslc-vert]", true, vertSpv);
            runCompiler(c[0] + " [glslc-frag]", buildGlslcCmd(defines, frag, fragSpv));
            runValidator(c[0] + " [glslc-frag]", true, fragSpv);
            runCompiler(c[0] + " [gl-frag]", buildGlslangCmd(false, defines, frag, glFragSpv));
            runValidator(c[0] + " [gl-frag]", false, glFragSpv);

            String dis = runCommandExpectSuccess(c[0] + " [spirv-dis]", List.of("spirv-dis", "--no-color", fragSpv.toString()));
            assertFalse(dis.contains("EarlyFragmentTests"));
            assertTrue(hasVarDecoration(dis, "v_Color", "RelaxedPrecision"), c[0] + ": custom main FS v_Color must match VS RelaxedPrecision");
            assertTrue(hasVarDecoration(dis, "fragColor", "RelaxedPrecision"), c[0] + ": custom main FS fragColor must carry RelaxedPrecision");
            assertFalse(hasVarDecoration(dis, "v_UVorLocal", "RelaxedPrecision"), c[0] + ": v_UVorLocal must stay highp");
            assertFalse(DISCARD_INSTR.matcher(dis).find(), c[0] + ": NO_FADE solid must have zero discard");
        }
    }

    @Test
    void polydiumMixinTerrainRgssSkipTakesStandardV3MainAndCompilesCleanly() throws Exception {
        String rawVsh = readClasspathText("/assets/sodium/shaders/blocks/block_layer_opaque.vsh");
        String rawFsh = readClasspathText("/assets/sodium/shaders/blocks/block_layer_opaque.fsh");

        // Case 1: Vanilla Sodium + Polydium MixinTerrainRgssSkip (direct sampleNearest, sampleRGSS stripped)
        String rgssSkipFsh = rawFsh.replace(
            "vec4 color = u_UseRGSS ? sampleRGSS(u_BlockTex, v_TexCoord, u_TexelSize) : sampleNearest(u_BlockTex, v_TexCoord, u_TexelSize);",
            "vec4 color = sampleNearest(u_BlockTex, v_TexCoord, u_TexelSize);"
        );
        int rgssIdx = rgssSkipFsh.indexOf("// Rotated Grid Super-Sampling");
        int mainIdx = rgssSkipFsh.indexOf("void main()");
        assertTrue(rgssIdx > 0 && mainIdx > rgssIdx);
        rgssSkipFsh = rgssSkipFsh.substring(0, rgssIdx) + rgssSkipFsh.substring(mainIdx);

        // Case 2: greedy_meshing + SGVulkanite + Polydium MixinTerrainRgssSkip
        String greedyVsh = applySgVulkaniteVshPatch(applyGreedyMeshingVshPatch(rawVsh));
        String greedyRgssSkipFsh = applySgVulkaniteFshPatch(applyGreedyMeshingFshPatch(rawFsh)).replace(
            "(u_UseRGSS ? sampleRGSS(u_BlockTex, _gm_TexCoord, u_TexelSize) : sampleNearest(u_BlockTex, _gm_TexCoord, u_TexelSize))",
            "sampleNearest(u_BlockTex, _gm_TexCoord, u_TexelSize)"
        );

        ShaderDefines vanillaDefs = v3Builder()
            .define(BorealiumShaderOptimizer.DEFINE_FADE_NONE)
            .define(BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST)
            .define(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY)
            .build();
        ShaderDefines greedyDefs = v3Builder()
            .define(BorealiumShaderOptimizer.DEFINE_FADE_NONE)
            .define(BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST)
            .define(BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED)
            .build();

        for (Object[] tc : new Object[][] {
            { "polydium-rgss-skip-vanilla", rawVsh, rgssSkipFsh, vanillaDefs, true },
            { "polydium-rgss-skip-greedy", greedyVsh, greedyRgssSkipFsh, greedyDefs, false }
        }) {
            String name = (String) tc[0];
            String vsh = (String) tc[1];
            String fsh = (String) tc[2];
            ShaderDefines defs = (ShaderDefines) tc[3];
            boolean expectNoDerivs = (boolean) tc[4];

            String xformVsh = resolveIncludes(BorealiumShaderTransformer.transform(
                BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, vsh, ShaderType.VERTEX, defs
            ));
            String xformFsh = resolveIncludes(BorealiumShaderTransformer.transform(
                BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, fsh, ShaderType.FRAGMENT, defs
            ));
            assertFalse(xformFsh.contains("_b_TexCoord"), name + ": must take standard FS_V3_STANDARD_MAIN, not custom adapter");
            assertFalse(xformFsh.contains("early_fragment_tests"));

            Path dir = Files.createDirectories(tempDir.resolve(name));
            Path vert = Files.writeString(dir.resolve("terrain.vert"), xformVsh);
            Path frag = Files.writeString(dir.resolve("terrain.frag"), xformFsh);
            Path vertSpv = dir.resolve("terrain.vert.spv");
            Path fragSpv = dir.resolve("terrain.frag.spv");
            runCompiler(name + " [glslc-vert]", buildGlslcCmd(defs, vert, vertSpv));
            runValidator(name + " [glslc-vert]", true, vertSpv);
            runCompiler(name + " [glslc-frag]", buildGlslcCmd(defs, frag, fragSpv));
            runValidator(name + " [glslc-frag]", true, fragSpv);

            String dis = runCommandExpectSuccess(name + " [spirv-dis]", List.of("spirv-dis", "--no-color", fragSpv.toString()));
            assertFalse(dis.contains("EarlyFragmentTests"));
            assertFalse(DISCARD_INSTR.matcher(dis).find(), name + ": NO_FADE solid must have zero discard");
            if (expectNoDerivs) {
                assertFalse(dis.contains("OpDPdx"), name + ": HW_FAST vanilla must strip OpDPdx");
                assertFalse(dis.contains("OpDPdy"), name + ": HW_FAST vanilla must strip OpDPdy");
            }
            assertFp16RewriteCompiles(name, fsh, defs, dir);
        }
    }

    @Test
    void polydiumLobbyRevealCompanionNoFadeStripsOnlySgvkBayerAndCompilesCleanly() throws Exception {
        String rawVsh = readClasspathText("/assets/sodium/shaders/blocks/block_layer_opaque.vsh");
        String rawFsh = readClasspathText("/assets/sodium/shaders/blocks/block_layer_opaque.fsh");

        // Simulate Polydium lobby-reveal + SGVulkanite Bayer discard + MixinTerrainRgssSkip
        String lobbyVsh = applySgVulkaniteVshPatch(rawVsh)
            .replace("void main() {", "layout(location = 5) out float v_PolydiumReveal;\nvoid main() {\n    v_PolydiumReveal = 1.0;");
        String lobbyFsh = applySgVulkaniteFshPatch(rawFsh)
            .replace(
                "vec4 color = u_UseRGSS ? sampleRGSS(u_BlockTex, v_TexCoord, u_TexelSize) : sampleNearest(u_BlockTex, v_TexCoord, u_TexelSize);",
                "vec4 color = sampleNearest(u_BlockTex, v_TexCoord, u_TexelSize);"
            )
            .replace(
                "void main() {",
                "layout(location = 5) in float v_PolydiumReveal;\nvoid main() {"
            )
            .replace(
                "fragColor = calculateFinalColor(color);",
                "fragColor = calculateFinalColor(color * vec4(vec3(v_PolydiumReveal), 1.0));"
            );

        ShaderDefines noFadeDefines = ShaderDefines.builder()
            .define("USE_VERTEX_COMPRESSION")
            .define("USE_FOG")
            .define(BorealiumShaderOptimizer.DEFINE_FADE_NONE)
            .define(BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST)
            .build();

        String xformVsh = BorealiumShaderTransformer.transform(
            BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, lobbyVsh, ShaderType.VERTEX, noFadeDefines
        );
        String xformFsh = BorealiumShaderTransformer.transform(
            BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, lobbyFsh, ShaderType.FRAGMENT, noFadeDefines
        );

        assertEquals(lobbyVsh, xformVsh, "Companion lobby-reveal VS must stay verbatim");
        assertTrue(BorealiumShaderTransformer.isCompanionTerrainPatchDetected());
        assertFalse(BorealiumShaderTransformer.isCompanionNoFadeBlocked());
        assertTrue(xformFsh.contains("v_PolydiumReveal"), "Lobby-reveal code must be preserved verbatim");
        assertFalse(xformFsh.contains("sgvkP"), "SGVulkanite Bayer discard block must be stripped");
        assertTrue(xformFsh.contains("texture(u_BlockTex, v_TexCoord)"), "HW_FAST should simplify direct sampleNearest");

        Path dir = Files.createDirectories(tempDir.resolve("polydium-lobby-nofade"));
        Path vert = Files.writeString(dir.resolve("terrain.vert"), resolveIncludes(xformVsh));
        Path frag = Files.writeString(dir.resolve("terrain.frag"), resolveIncludes(xformFsh));
        Path vertSpv = dir.resolve("terrain.vert.spv");
        Path fragSpv = dir.resolve("terrain.frag.spv");
        runCompiler("lobby-nofade [glslc-vert]", buildGlslcCmd(noFadeDefines, vert, vertSpv));
        runValidator("lobby-nofade [glslc-vert]", true, vertSpv);
        runCompiler("lobby-nofade [glslc-frag]", buildGlslcCmd(noFadeDefines, frag, fragSpv));
        runValidator("lobby-nofade [glslc-frag]", true, fragSpv);

        String dis = runCommandExpectSuccess("lobby-nofade [spirv-dis]", List.of("spirv-dis", "--no-color", fragSpv.toString()));
        assertFalse(DISCARD_INSTR.matcher(dis).find(), "Companion NO_FADE SOLID must have zero discard for AGX_PASS_TYPE_OPAQUE HSR");
        assertFalse(dis.contains("EarlyFragmentTests"));
    }

    private static ShaderDefines.Builder v3Builder() {
        return ShaderDefines.builder()
            .define("USE_VERTEX_COMPRESSION")
            .define("USE_FOG")
            .define(BorealiumShaderOptimizer.DEFINE_V3);
    }

    private static ShaderDefines oitDefines(String stageDefine, boolean alphaOnly, String fadeDefine) {
        ShaderDefines.Builder b = v3Builder()
            .define("ALPHA_CUTOUT", 0.01f)
            .define("OIT")
            .define("OIT_WAVELET_RANK", 2)
            .define("OIT_COEFF_COUNT", 8)
            .define("OIT_COEFF_ATTACHMENT_COUNT", 2)
            .define(stageDefine)
            .define(fadeDefine)
            .define(BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST)
            .define(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY);
        if (alphaOnly) {
            b.define("OIT_ALPHA_ONLY");
        }
        return b.build();
    }

    private static String applySgVulkaniteVshPatch(String rawVsh) {
        return rawVsh.replaceAll(
            "(\\w+)\\s*=\\s*\\(chunkFade < 0\\) \\? 1\\.0 : fade;",
            "$1 = (chunkFade == -1) ? 1.0 : (chunkFade < -1 ? 1.0 - clamp(float(u_CurrentTime - (-chunkFade - 2)) * u_FadePeriodInv, 0.0, 1.0) : fade);"
        );
    }

    private static String applySgVulkaniteFshPatch(String rawFsh) {
        String fadeVar = rawFsh.contains("v_fadeFactor") ? "v_fadeFactor" : "fadeFactor";
        String sgvkDitherSnippet =
            "    { uvec2 sgvkP = uvec2(gl_FragCoord.xy) & 3u; uint sgvkV = sgvkP.x ^ sgvkP.y;\n" +
            "        if (" + fadeVar + " < 1.0 && (float((sgvkV & 1u) << 3 | (sgvkP.y & 1u) << 2 | (sgvkV & 2u) | (sgvkP.y & 2u) >> 1) + 0.5) / 16.0 >= " + fadeVar + ") discard; }\n" +
            "    float factor = 1.0;";
        String patched = rawFsh.replace("    float factor = " + fadeVar + ";", sgvkDitherSnippet);
        assertNotEquals(rawFsh, patched, "SGVulkanite fixture must patch calculateFinalColor");
        return patched;
    }

    private static String applyGreedyMeshingVshPatch(String rawVsh) {
        return rawVsh.replace(
            "void main() {",
            "layout(location = 4) out vec3 v_BlockPos;\nlayout(location = 5) flat out int v_GreedyFaceId;\n\nvoid main() {\n" +
            "    int _gm_id = int(round(_vert_color.a * 255.0));\n" +
            "    v_BlockPos = _vert_position;\n" +
            "    v_GreedyFaceId = _gm_id;"
        );
    }

    private static String applyGreedyMeshingFshPatch(String rawFsh) {
        int mainIdx = rawFsh.indexOf("void main() {");
        assertTrue(mainIdx > 0);
        int mainBrace = rawFsh.indexOf('{', mainIdx);
        String beforeMain = rawFsh.substring(0, mainBrace + 1);
        String afterMain = rawFsh.substring(mainBrace + 1)
            .replaceAll("(?<![a-zA-Z0-9_])v_TexCoord(?![a-zA-Z0-9_])", "_gm_TexCoord")
            .replaceAll("(?<![a-zA-Z0-9_])v_Color(?![a-zA-Z0-9_])", "_gm_VertexColor");
        return (beforeMain + afterMain)
            .replace(
                "void main() {",
                "layout(location = 4) in vec3 v_BlockPos;\nlayout(location = 5) flat in int v_GreedyFaceId;\n\nvoid main() {\n" +
                "    // ---- Greedy Meshing UV tiling ----\n" +
                "    int _gm_faceId = v_GreedyFaceId;\n" +
                "    bool _gm_isGreedy = _gm_faceId >= 234 && _gm_faceId <= 251;\n" +
                "    vec4 _gm_VertexColor = v_Color;\n" +
                "    if (_gm_isGreedy) _gm_VertexColor.a = 1.0;\n" +
                "    vec2 _gm_TexCoord = v_TexCoord;\n" +
                "    vec2 _gm_du = vec2(0.0);\n" +
                "    vec2 _gm_dv = vec2(0.0);\n" +
                "    vec2 _gm_texelScreenSize = vec2(0.0);\n" +
                "    if (_gm_isGreedy) {\n" +
                "        int _gm_spritePixels;\n" +
                "        int _gm_face;\n" +
                "        if (_gm_faceId <= 239) { _gm_spritePixels = 64; _gm_face = _gm_faceId - 234; }\n" +
                "        else if (_gm_faceId <= 245) { _gm_spritePixels = 32; _gm_face = _gm_faceId - 240; }\n" +
                "        else { _gm_spritePixels = 16; _gm_face = _gm_faceId - 246; }\n" +
                "        vec2 _gm_pixelSize = 1.0 / vec2(textureSize(u_BlockTex, 0));\n" +
                "        vec2 _gm_spriteSize = float(_gm_spritePixels) * _gm_pixelSize;\n" +
                "        vec2 _gm_spriteOrigin = v_TexCoord - _gm_spriteSize * 0.5;\n" +
                "        vec2 _gm_local;\n" +
                "        if      (_gm_face == 0) _gm_local = vec2(fract(v_BlockPos.x), 1.0 - fract(v_BlockPos.z));\n" +
                "        else if (_gm_face == 1) _gm_local = fract(v_BlockPos.xz);\n" +
                "        else if (_gm_face == 2) _gm_local = vec2(1.0 - fract(v_BlockPos.x), 1.0 - fract(v_BlockPos.y));\n" +
                "        else if (_gm_face == 3) _gm_local = vec2(fract(v_BlockPos.x), 1.0 - fract(v_BlockPos.y));\n" +
                "        else if (_gm_face == 4) _gm_local = vec2(fract(v_BlockPos.z), 1.0 - fract(v_BlockPos.y));\n" +
                "        else                    _gm_local = vec2(1.0 - fract(v_BlockPos.z), 1.0 - fract(v_BlockPos.y));\n" +
                "        vec2 _gm_uv = _gm_spriteOrigin + _gm_local * _gm_spriteSize;\n" +
                "        vec2 _gm_halfTexel = _gm_pixelSize * 0.5;\n" +
                "        _gm_TexCoord = clamp(_gm_uv, _gm_spriteOrigin + _gm_halfTexel, _gm_spriteOrigin + _gm_spriteSize - _gm_halfTexel);\n" +
                "        if (_gm_face <= 1) { _gm_du = dFdx(v_BlockPos.xz) * _gm_spriteSize; _gm_dv = dFdy(v_BlockPos.xz) * _gm_spriteSize; }\n" +
                "        else if (_gm_face <= 3) { _gm_du = dFdx(v_BlockPos.xy) * _gm_spriteSize; _gm_dv = dFdy(v_BlockPos.xy) * _gm_spriteSize; }\n" +
                "        else { _gm_du = dFdx(v_BlockPos.zy) * _gm_spriteSize; _gm_dv = dFdy(v_BlockPos.zy) * _gm_spriteSize; }\n" +
                "        _gm_texelScreenSize = sqrt(_gm_du * _gm_du + _gm_dv * _gm_dv);\n" +
                "    }\n" +
                "    // ---- End Greedy Meshing ----\n"
            )
            .replace(
                "vec4 color = u_UseRGSS ? sampleRGSS(u_BlockTex, _gm_TexCoord, u_TexelSize) : sampleNearest(u_BlockTex, _gm_TexCoord, u_TexelSize);",
                "vec4 color = _gm_isGreedy ? sampleNearest(u_BlockTex, _gm_TexCoord, u_TexelSize, _gm_du, _gm_dv, _gm_texelScreenSize) : (u_UseRGSS ? sampleRGSS(u_BlockTex, _gm_TexCoord, u_TexelSize) : sampleNearest(u_BlockTex, _gm_TexCoord, u_TexelSize));"
            );
    }

    private static void assertFp16RewriteCompiles(String name, String srcFsh, ShaderDefines defines, Path dir) throws Exception {
        String v3 = BorealiumShaderTransformer.transform(
            BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, srcFsh, ShaderType.FRAGMENT, defines);
        String fp16 = TerrainFp16Optimizer.transform(
            BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, ShaderType.FRAGMENT, v3, defines);
        assertNotEquals(v3, fp16, name + ": V3 terrain FS must receive the FP16 rewrite");
        Path frag = Files.writeString(dir.resolve("terrain.fp16.frag"), resolveIncludes(fp16));
        Path spv = dir.resolve("terrain.fp16.frag.spv");
        runCompiler(name + " [glslc-frag-fp16]", buildGlslcCmd(defines, frag, spv));
        runValidator(name + " [glslc-frag-fp16]", true, spv);
        String dis = runCommandExpectSuccess(name + " [spirv-dis-fp16]", List.of("spirv-dis", "--no-color", spv.toString()));
        assertTrue(dis.contains("OpTypeFloat 16"), name + ": FP16 terrain FS must emit OpTypeFloat 16");
        assertTrue(Pattern.compile("OpFConvert %v4half").matcher(dis).find(), name + ": texture returns must narrow to f16vec4");
        assertFalse(dis.contains("%v2half"), name + ": UV math must stay FP32");
    }

    private static boolean isVarOfType(String spirvDis, String varName, String ptrTypeName) {
        Pattern namePattern = Pattern.compile("OpName (%\\S+) \"" + Pattern.quote(varName) + "\"");
        Matcher m = namePattern.matcher(spirvDis);
        if (!m.find()) {
            return false;
        }
        String id = m.group(1);
        return spirvDis.contains(id + " = OpVariable " + ptrTypeName + " ");
    }

    private static boolean hasVarDecoration(String spirvDis, String varName, String decoration) {
        Pattern namePattern = Pattern.compile("OpName (%\\S+) \"" + Pattern.quote(varName) + "\"");
        Matcher m = namePattern.matcher(spirvDis);
        while (m.find()) {
            String id = m.group(1);
            if (spirvDis.contains(id + " = OpVariable %_ptr_Input_")
                || spirvDis.contains(id + " = OpVariable %_ptr_Output_")) {
                return spirvDis.contains("OpDecorate " + id + " " + decoration);
            }
        }
        return false;
    }

    private record ShaderVariant(
        String name,
        String srcVsh,
        String srcFsh,
        boolean expectDiscard,
        boolean expectBayerBeforeTexture,
        boolean expectPackedOrigin,
        boolean expectVec3Color,
        boolean expectNoDerivatives,
        boolean expectRgssLog2,
        boolean expectPerVertexFog,
        ShaderDefines defines
    ) {}

    private static List<String> buildGlslangCmd(
        boolean vulkan,
        ShaderDefines defines,
        Path srcPath,
        Path outSpv
    ) {
        List<String> cmd = new ArrayList<>();
        cmd.add("glslangValidator");
        cmd.add(vulkan ? "-V" : "-G");
        cmd.add("--auto-map-bindings");
        cmd.add("--auto-map-locations");
        addDefineFlags(cmd, defines);
        cmd.add("-o");
        cmd.add(outSpv.toString());
        cmd.add(srcPath.toString());
        return cmd;
    }

    private static List<String> buildGlslcCmd(
        ShaderDefines defines,
        Path srcPath,
        Path outSpv
    ) {
        List<String> cmd = new ArrayList<>();
        cmd.add("glslc");
        cmd.add("--target-env=vulkan1.2");
        cmd.add("-fauto-bind-uniforms");
        cmd.add("-Werror");
        addDefineFlags(cmd, defines);
        cmd.add("-o");
        cmd.add(outSpv.toString());
        cmd.add(srcPath.toString());
        return cmd;
    }

    private static void addDefineFlags(List<String> cmd, ShaderDefines defines) {
        defines.values().forEach((k, v) -> cmd.add("-D" + k + "=" + v));
        defines.flags().forEach(k -> cmd.add("-D" + k));
    }

    private static void runValidator(String label, boolean vulkan, Path spvPath) throws Exception {
        runCommandExpectSuccess(
            label + " [spirv-val]",
            List.of("spirv-val", "--target-env", vulkan ? "vulkan1.2" : "opengl4.5", spvPath.toString())
        );
    }

    private static void runCompiler(String label, List<String> cmd) throws Exception {
        String out = runCommandExpectSuccess(label, cmd);
        String lower = out.toLowerCase();
        assertFalse(lower.contains("warning"), label + " emitted compiler warning:\n" + out);
        assertFalse(lower.contains("error"), label + " emitted compiler error:\n" + out);
    }

    private static String runCommandExpectSuccess(String label, List<String> cmd) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String output;
        try (InputStream is = p.getInputStream()) {
            output = new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
        int exit = p.waitFor();
        assertEquals(0, exit, label + " failed (exit=" + exit + ") cmd=" + String.join(" ", cmd) + "\n" + output);
        return output;
    }

    private static String resolveIncludes(String src) throws IOException {
        return resolveIncludes(src, 0);
    }

    private static String resolveIncludes(String src, int depth) throws IOException {
        if (depth > 8) {
            throw new IllegalStateException("Include recursion exceeded max depth");
        }
        String normalized = src.replace("\r\n", "\n").replace('\r', '\n');
        Matcher m = NAMESPACED_INCLUDE.matcher(normalized);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String ns = m.group(1);
            String file = m.group(2);
            String incContent = readClasspathText("/assets/" + ns + "/shaders/include/" + file);
            String resolved = resolveIncludes(incContent, depth + 1);
            m.appendReplacement(sb, Matcher.quoteReplacement(resolved));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String readClasspathText(String resourcePath) throws IOException {
        try (InputStream is = ShaderValidationTest.class.getResourceAsStream(resourcePath)) {
            assertNotNull(is, "Missing classpath resource: " + resourcePath);
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
