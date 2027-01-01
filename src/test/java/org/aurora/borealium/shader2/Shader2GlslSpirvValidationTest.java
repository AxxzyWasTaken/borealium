package org.aurora.borealium.shader2;

import com.mojang.renderpearl.api.pipeline.ShaderType;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Compiles and validates EVERY Wave 2F1 rewritten GLSL shader extracted from real
 * {@code /tmp/borealium-ref/pack/mc-26.3.jar} using {@code glslc -Werror -O -g},
 * {@code glslangValidator -V}, and {@code spirv-val --target-env vulkan1.2}.
 */
final class Shader2GlslSpirvValidationTest {
    private static final Path MC_JAR = Path.of("/tmp/borealium-ref/pack/mc-26.3.jar");
    private static final Pattern INCLUDE_PATTERN =
        Pattern.compile("^\\s*#include\\s+<minecraft:([^>]+)>\\s*$", Pattern.MULTILINE);

    private static Map<String, String> vanillaShaders;
    private static Map<String, String> vanillaIncludes;

    @TempDir
    Path tempDir;

    @BeforeAll
    static void loadVanillaShadersFromJar() throws IOException {
        assertTrue(Files.isRegularFile(MC_JAR), "Expected MC 26.3 jar at " + MC_JAR);
        vanillaShaders = new HashMap<>();
        vanillaIncludes = new HashMap<>();
        try (ZipFile zip = new ZipFile(MC_JAR.toFile())) {
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                String name = e.getName();
                if (e.isDirectory() || !name.startsWith("assets/minecraft/shaders/")) {
                    continue;
                }
                String text = new String(zip.getInputStream(e).readAllBytes(), StandardCharsets.UTF_8);
                if (name.startsWith("assets/minecraft/shaders/include/")) {
                    String incName = name.substring("assets/minecraft/shaders/include/".length());
                    vanillaIncludes.put("minecraft:" + incName, text);
                } else {
                    String rel = name.substring("assets/minecraft/shaders/".length());
                    vanillaShaders.put(rel, text);
                }
            }
        }
        assertFalse(vanillaShaders.isEmpty(), "Loaded vanilla shaders from mc-26.3.jar");
        assertFalse(vanillaIncludes.isEmpty(), "Loaded vanilla includes from mc-26.3.jar");
    }

    @Test
    void allRegisteredVanillaFingerprintsMatchMc263Jar() {
        for (Map.Entry<String, String> entry : VanillaShaderFingerprints.allFingerprints().entrySet()) {
            String key = entry.getKey();
            int sep = key.indexOf('|');
            String id = key.substring(0, sep);
            String kind = key.substring(sep + 1);
            if ("inc".equals(kind)) {
                String src = vanillaIncludes.get(id);
                assertNotNull(src, "Missing vanilla include in jar: " + id);
                assertTrue(VanillaShaderFingerprints.isVanillaInclude(id, src), "Hash mismatch for include: " + id);
            } else {
                String rel = id.substring("minecraft:".length()) + "." + kind;
                String src = vanillaShaders.get(rel);
                assertNotNull(src, "Missing vanilla shader in jar: " + rel);
                ShaderType type = "vsh".equals(kind) ? ShaderType.VERTEX : ShaderType.FRAGMENT;
                assertTrue(VanillaShaderFingerprints.isVanillaShader(id, type, src), "Hash mismatch for shader: " + key);
            }
        }
    }

    @Test
    void validateOitCompositeAndDepthBoundsCullShaders() throws Exception {
        Map<String, String> optIncludes = optimizedIncludes();

        String rawComposite = vanillaShaders.get("core/oit_composite.fsh");
        String optComposite = OitShaderOptimizer.transformCoreShader(
            OitShaderOptimizer.SHADER_OIT_COMPOSITE, ShaderType.FRAGMENT, rawComposite
        );
        assertNotEquals(rawComposite, optComposite);
        assertFalse(optComposite.contains("early_fragment_tests"));
        assertFalse(optComposite.contains("float16_t"));
        assertTrue(optComposite.contains("c0.x < 1e-6 && dot(accumulatedColor.rgb, vec3(1.0)) < 1e-5"));

        // Rank-2 (fast path) AND Rank-3 (vanilla fallback) — strictly FP32 in compiled SPIR-V
        byte[] spvCompositeRank2 = compileAndValidate(
            "oit_composite_rank2", ShaderType.FRAGMENT, optComposite, optIncludes,
            Map.of("OIT", "", "OIT_WAVELET_RANK", "2", "OIT_COEFF_COUNT", "8", "OIT_COEFF_ATTACHMENT_COUNT", "2", "RENDERPEARL_DEPTH_IS_ZERO_TO_ONE", "")
        );
        assertSpirvAvoidsFloat16(spvCompositeRank2, "oit_composite_rank2");
        compileAndValidate(
            "oit_composite_rank3_fallback", ShaderType.FRAGMENT, optComposite, optIncludes,
            Map.of("OIT", "", "OIT_WAVELET_RANK", "3", "OIT_COEFF_COUNT", "16", "OIT_COEFF_ATTACHMENT_COUNT", "4", "RENDERPEARL_DEPTH_IS_ZERO_TO_ONE", "")
        );

        String rawCull = vanillaShaders.get("core/oit_depth_bounds_cull.fsh");
        String optCull = OitShaderOptimizer.transformCoreShader(
            OitShaderOptimizer.SHADER_OIT_DEPTH_BOUNDS_CULL, ShaderType.FRAGMENT, rawCull
        );
        assertFalse(optCull.contains("early_fragment_tests"));
        assertFalse(optCull.contains("float16_t"));
        assertFalse(optCull.contains("opaqueOitDeviceDepth == 0.0"),
            "oit_depth_bounds_cull must not contain the removed no-op branch");
        assertTrue(
            optCull.contains("min(furthestBoundLinearDepth, opaqueOitLinearDepth)"),
            "oit_depth_bounds_cull must clamp furthestBoundLinearDepth against opaqueOitLinearDepth"
        );
        compileAndValidate(
            "oit_depth_bounds_cull_z01", ShaderType.FRAGMENT, optCull, optIncludes,
            Map.of("OIT_COEFF_COUNT", "8", "RENDERPEARL_DEPTH_IS_ZERO_TO_ONE", "")
        );
        compileAndValidate(
            "oit_depth_bounds_cull_gl", ShaderType.FRAGMENT, optCull, optIncludes,
            Map.of("OIT_COEFF_COUNT", "8")
        );
    }

    @Test
    void validateOitIncludesAcrossAllStagesAndExplicitDepthModes() throws Exception {
        Map<String, String> optIncludes = optimizedIncludes();
        String addInc = optIncludes.get(OitShaderOptimizer.INCLUDE_OIT_ADD_TRANSMITTANCE);
        String sampleInc = optIncludes.get(OitShaderOptimizer.INCLUDE_OIT_SAMPLE);
        assertFalse(addInc.contains("float16_t"));
        assertFalse(sampleInc.contains("float16_t"));
        assertTrue(addInc.contains("#if OIT_WAVELET_RANK == 2 && OIT_COEFF_COUNT == 8 && OIT_COEFF_ATTACHMENT_COUNT == 2"));
        assertTrue(sampleInc.contains("#if OIT_WAVELET_RANK == 2 && OIT_COEFF_COUNT == 8"));

        String[] oitConsumers = {"core/clouds.fsh", "core/entity.fsh", "core/item.fsh", "core/block.fsh", "core/particle.fsh", "core/text.fsh"};
        for (String rel : oitConsumers) {
            String id = "minecraft:" + rel.substring(0, rel.length() - 4);
            String raw = vanillaShaders.get(rel);
            String optFp16 = NonTerrainShaderOptimizer.transform(id, ShaderType.FRAGMENT, raw, false, true);
            String tag = rel.replace('/', '_').replace('.', '_');

            // OIT_TRANSMITTANCE without explicit depth (Linux Honeykrisp) and with explicit depth (macOS MoltenVK)
            Map<String, String> transHk = oitStageDefines("OIT_TRANSMITTANCE", true, false);
            byte[] spvTransHk = compileAndValidate(tag + "_oit_trans_hk", ShaderType.FRAGMENT, optFp16, optIncludes, transHk);
            assertSpirvAvoidsFloat16(spvTransHk, tag + "_oit_trans_hk");

            Map<String, String> transMvk = oitStageDefines("OIT_TRANSMITTANCE", true, true);
            compileAndValidate(tag + "_oit_trans_mvk", ShaderType.FRAGMENT, optFp16, optIncludes, transMvk);

            // OIT_ACCUMULATE without explicit depth (Linux Honeykrisp) and with explicit depth (macOS MoltenVK)
            Map<String, String> accumHk = oitStageDefines("OIT_ACCUMULATE", false, false);
            byte[] spvAccumHk = compileAndValidate(tag + "_oit_accum_hk", ShaderType.FRAGMENT, optFp16, optIncludes, accumHk);
            assertSpirvAvoidsFloat16(spvAccumHk, tag + "_oit_accum_hk");

            Map<String, String> accumMvk = oitStageDefines("OIT_ACCUMULATE", false, true);
            compileAndValidate(tag + "_oit_accum_mvk", ShaderType.FRAGMENT, optFp16, optIncludes, accumMvk);

            // OIT_DEPTH_BOUNDS
            Map<String, String> bounds = oitStageDefines("OIT_DEPTH_BOUNDS", true, false);
            compileAndValidate(tag + "_oit_bounds", ShaderType.FRAGMENT, optFp16, optIncludes, bounds);

            // Rank-3 fallback check on clouds
            if (rel.equals("core/clouds.fsh")) {
                Map<String, String> r3 = new LinkedHashMap<>(accumHk);
                r3.put("OIT_WAVELET_RANK", "3");
                r3.put("OIT_COEFF_COUNT", "16");
                r3.put("OIT_COEFF_ATTACHMENT_COUNT", "4");
                compileAndValidate(tag + "_oit_accum_rank3", ShaderType.FRAGMENT, optFp16, optIncludes, r3);
            }
        }
    }

    @Test
    void validateAllNonTerrainCoreAndPostShadersInFp32AndFp16() throws Exception {
        Map<String, String> optIncludes = optimizedIncludes();

        // End Portal (15 layers & 16 gateway layers, FP32 & FP16)
        String rawPortal = vanillaShaders.get("core/rendertype_end_portal.fsh");
        for (boolean fp16 : new boolean[]{false, true}) {
            String opt = NonTerrainShaderOptimizer.transform(
                NonTerrainShaderOptimizer.SHADER_END_PORTAL, ShaderType.FRAGMENT, rawPortal, false, fp16
            );
            assertSafetyInvariants(opt, fp16);
            byte[] spv = compileAndValidate(
                "end_portal_fp16_" + fp16, ShaderType.FRAGMENT, opt, optIncludes,
                Map.of("PORTAL_LAYERS", "15")
            );
            if (fp16) {
                assertSpirvUsesFloat16(spv, "end_portal");
            }
            compileAndValidate(
                "end_gateway_fp16_" + fp16, ShaderType.FRAGMENT, opt, optIncludes,
                Map.of("PORTAL_LAYERS", "16")
            );
        }

        // Post shaders MUST stay strictly FP32 even when allowFloat16 == true
        String[] postShaders = {
            "post/box_blur.fsh",
            "post/entity_outline_box_blur.fsh",
            "post/entity_sobel.fsh",
            "post/color_convolve.fsh",
            "post/bits.fsh"
        };
        for (String rel : postShaders) {
            String id = "minecraft:" + rel.substring(0, rel.length() - 4);
            String raw = vanillaShaders.get(rel);
            for (boolean fp16 : new boolean[]{false, true}) {
                String opt = NonTerrainShaderOptimizer.transform(id, ShaderType.FRAGMENT, raw, false, fp16);
                assertSafetyInvariants(opt, false);
                byte[] spv = compileAndValidate(
                    rel.replace('/', '_') + "_fp16_" + fp16, ShaderType.FRAGMENT, opt, optIncludes, Map.of()
                );
                assertSpirvAvoidsFloat16(spv, rel + "_fp16_" + fp16);
            }
        }

        // Paired VS+FS shaders (check lockstep varying locations + non-OIT FP16 + full vec4 lightMapColor)
        List<Map<String, String>> entityVariants = List.of(
            Map.of(),
            Map.of("NO_OVERLAY", ""),
            Map.of("NO_OVERLAY", "", "EMISSIVE", ""),
            Map.of("PER_FACE_LIGHTING", "", "NO_OVERLAY", ""),
            Map.of("PER_FACE_LIGHTING", "", "GLINT", "", "ALPHA_CUTOUT", "0.1"),
            Map.of("DISSOLVE", "", "NO_CARDINAL_LIGHTING", "", "APPLY_TEXTURE_MATRIX", ""),
            oitStageDefines("OIT_ACCUMULATE", false, false),
            oitStageDefines("OIT_TRANSMITTANCE", true, false)
        );
        validatePairedShader(NonTerrainShaderOptimizer.SHADER_ENTITY, "core/entity", entityVariants, optIncludes, true);
        // Verify entity VS+FS drops lightMapColor varying under default/NO_OVERLAY (BOREALIUM_PREMUL_LIGHTMAP)
        // while preserving it under PER_FACE_LIGHTING, DISSOLVE, and GLINT.
        String pairedEntityVsh = NonTerrainShaderOptimizer.transform(
            NonTerrainShaderOptimizer.SHADER_ENTITY, ShaderType.VERTEX, vanillaShaders.get("core/entity.vsh"), true, false
        );
        String pairedEntityFsh = NonTerrainShaderOptimizer.transform(
            NonTerrainShaderOptimizer.SHADER_ENTITY, ShaderType.FRAGMENT, vanillaShaders.get("core/entity.fsh"), true, false
        );
        byte[] entityPremulVsSpv = compileAndValidate("entity_premul_vs", ShaderType.VERTEX, pairedEntityVsh, optIncludes, Map.of());
        byte[] entityPremulFsSpv = compileAndValidate("entity_premul_fs", ShaderType.FRAGMENT, pairedEntityFsh, optIncludes, Map.of());
        assertFalse(disassemble(entityPremulVsSpv, "entity_premul_vs").contains("\"lightMapColor\""),
            "Default paired entity.vsh must drop lightMapColor varying via VS premultiply");
        assertFalse(disassemble(entityPremulFsSpv, "entity_premul_fs").contains("\"lightMapColor\""),
            "Default paired entity.fsh must drop lightMapColor varying via VS premultiply");
        for (Map<String, String> exclDefs : List.of(
            Map.of("PER_FACE_LIGHTING", ""),
            Map.of("DISSOLVE", ""),
            Map.of("GLINT", "")
        )) {
            String key = String.join("_", exclDefs.keySet());
            byte[] vsSpv = compileAndValidate("entity_excl_" + key + "_vs", ShaderType.VERTEX, pairedEntityVsh, optIncludes, exclDefs);
            byte[] fsSpv = compileAndValidate("entity_excl_" + key + "_fs", ShaderType.FRAGMENT, pairedEntityFsh, optIncludes, exclDefs);
            assertTrue(disassemble(vsSpv, "entity_excl_" + key + "_vs").contains("\"lightMapColor\""),
                "Excluded variant " + key + " entity.vsh must keep lightMapColor varying");
            assertTrue(disassemble(fsSpv, "entity_excl_" + key + "_fs").contains("\"lightMapColor\""),
                "Excluded variant " + key + " entity.fsh must keep lightMapColor varying");
        }

        List<Map<String, String>> itemVariants = List.of(
            Map.of(),
            Map.of("GLINT", "", "GLINT_SPECIAL", "", "ALPHA_CUTOUT", "0.1"),
            oitStageDefines("OIT_ACCUMULATE", false, false),
            oitStageDefines("OIT_TRANSMITTANCE", true, false)
        );
        validatePairedShader(NonTerrainShaderOptimizer.SHADER_ITEM, "core/item", itemVariants, optIncludes, true);
        String pairedItemVsh = NonTerrainShaderOptimizer.transform(
            NonTerrainShaderOptimizer.SHADER_ITEM, ShaderType.VERTEX, vanillaShaders.get("core/item.vsh"), true, false
        );
        String pairedItemFsh = NonTerrainShaderOptimizer.transform(
            NonTerrainShaderOptimizer.SHADER_ITEM, ShaderType.FRAGMENT, vanillaShaders.get("core/item.fsh"), true, false
        );
        byte[] itemPremulVsSpv = compileAndValidate("item_premul_vs", ShaderType.VERTEX, pairedItemVsh, optIncludes, Map.of());
        byte[] itemPremulFsSpv = compileAndValidate("item_premul_fs", ShaderType.FRAGMENT, pairedItemFsh, optIncludes, Map.of());
        assertFalse(disassemble(itemPremulVsSpv, "item_premul_vs").contains("\"lightMapColor\""),
            "Default paired item.vsh must drop lightMapColor varying via VS premultiply");
        assertFalse(disassemble(itemPremulFsSpv, "item_premul_fs").contains("\"lightMapColor\""),
            "Default paired item.fsh must drop lightMapColor varying via VS premultiply");
        byte[] itemGlintFsSpv = compileAndValidate("item_glint_fs", ShaderType.FRAGMENT, pairedItemFsh, optIncludes, Map.of("GLINT", ""));
        assertTrue(disassemble(itemGlintFsSpv, "item_glint_fs").contains("\"lightMapColor\""),
            "GLINT item.fsh must keep lightMapColor varying");

        validatePairedShader(
            NonTerrainShaderOptimizer.SHADER_BLOCK, "core/block",
            List.of(Map.of(), Map.of("ALPHA_CUTOUT", "0.5"), oitStageDefines("OIT_ACCUMULATE", false, false)),
            optIncludes, true
        );
        validatePairedShader(
            NonTerrainShaderOptimizer.SHADER_SKY, "core/sky",
            List.of(Map.of()),
            optIncludes, true
        );
        validatePairedShader(
            NonTerrainShaderOptimizer.SHADER_PARTICLE, "core/particle",
            List.of(Map.of(), oitStageDefines("OIT_ACCUMULATE", false, false)),
            optIncludes, true
        );
        validatePairedShader(
            NonTerrainShaderOptimizer.SHADER_TEXT, "core/text",
            List.of(
                Map.of(),
                Map.of("IS_GUI", "", "IS_GRAYSCALE", ""),
                Map.of("IS_SEE_THROUGH", ""),
                oitStageDefines("OIT_ACCUMULATE", false, false)
            ),
            optIncludes, false
        );

        // Fragment-only non-OIT FP16 world core shaders
        for (String rel : new String[]{"core/clouds.fsh", "core/glint.fsh"}) {
            String id = "minecraft:" + rel.substring(0, rel.length() - 4);
            String raw = vanillaShaders.get(rel);
            String optFp16 = NonTerrainShaderOptimizer.transform(id, ShaderType.FRAGMENT, raw, false, true);
            assertSafetyInvariants(optFp16, true);
            byte[] spv = compileAndValidate(
                rel.replace('/', '_') + "_fp16", ShaderType.FRAGMENT, optFp16, optIncludes, Map.of()
            );
            assertSpirvUsesFloat16(spv, rel);
        }

        // GUI / HUD core shaders MUST stay strictly FP32 (both untouched and depth-write-off discard-stripped)
        for (String rel : new String[]{"core/gui.fsh", "core/position_tex_color.fsh"}) {
            String id = "minecraft:" + rel.substring(0, rel.length() - 4);
            String raw = vanillaShaders.get(rel);
            String optFp16 = NonTerrainShaderOptimizer.transform(id, ShaderType.FRAGMENT, raw, false, true);
            assertEquals(raw, optFp16, rel + " must stay strictly untouched FP32 when discard strip not eligible");
            assertSafetyInvariants(optFp16, false);
            byte[] spv = compileAndValidate(
                rel.replace('/', '_') + "_fp32", ShaderType.FRAGMENT, optFp16, optIncludes, Map.of()
            );
            assertSpirvAvoidsFloat16(spv, rel);

            // Depth-write-off zero-alpha-no-op discard-free variant
            String noDiscard = NonTerrainShaderOptimizer.transform(id, ShaderType.FRAGMENT, raw, false, true, true);
            assertNotEquals(raw, noDiscard, rel + " must strip discard when pipeline eligible");
            assertFalse(noDiscard.contains("discard"));
            assertSafetyInvariants(noDiscard, false);
            byte[] noDiscardSpv = compileAndValidate(
                rel.replace('/', '_') + "_nodiscard_fp32", ShaderType.FRAGMENT, noDiscard, optIncludes, Map.of()
            );
            assertSpirvAvoidsFloat16(noDiscardSpv, rel + "_nodiscard");
            String dis = disassemble(noDiscardSpv, rel + "_nodiscard");
            assertFalse(dis.contains("OpKill") || dis.contains("OpDemoteToHelperInvocation"),
                rel + " discard-free SPIR-V must contain zero OpKill/OpDemoteToHelperInvocation");
        }
    }

    @Test
    void shadercPerformanceOptPreservesOpNamesAndShrinksSpirv() throws Exception {
        Map<String, String> optIncludes = optimizedIncludes();
        String rawComposite = vanillaShaders.get("core/oit_composite.fsh");
        String optComposite = OitShaderOptimizer.transformCoreShader(
            OitShaderOptimizer.SHADER_OIT_COMPOSITE, ShaderType.FRAGMENT, rawComposite
        );
        Map<String, String> defs = Map.of(
            "OIT", "", "OIT_WAVELET_RANK", "2", "OIT_COEFF_COUNT", "8",
            "OIT_COEFF_ATTACHMENT_COUNT", "2", "RENDERPEARL_DEPTH_IS_ZERO_TO_ONE", ""
        );
        String expanded = inlineIncludes(optComposite, optIncludes);
        Path glsl = tempDir.resolve("oit_opt_cmp.frag");
        Files.writeString(glsl, expanded, StandardCharsets.UTF_8);

        Path spvO0 = tempDir.resolve("oit_O0.spv");
        Path spvO = tempDir.resolve("oit_O.spv");
        runGlslc(glsl, spvO0, defs, "-O0");
        runGlslc(glsl, spvO, defs, "-O");

        byte[] bytesO0 = Files.readAllBytes(spvO0);
        byte[] bytesO = Files.readAllBytes(spvO);
        assertTrue(bytesO.length < bytesO0.length,
            "Expected -O SPIR-V (" + bytesO.length + ") < -O0 (" + bytesO0.length + ")");

        String dis = runCommand(List.of("spirv-dis", spvO.toString()));
        assertTrue(dis.contains("OpName") && dis.contains("\"Sampler0\"") && dis.contains("\"Coeff0\""),
            "Expected -O -g to preserve OpName reflection symbols");
        assertTrue(SpirvDiskCache.isValidSpirv(bytesO));
    }

    private void validatePairedShader(
        String shaderId,
        String relBase,
        List<Map<String, String>> defineVariants,
        Map<String, String> includes,
        boolean expectsNonOitFp16
    ) throws Exception {
        String rawVsh = vanillaShaders.get(relBase + ".vsh");
        String rawFsh = vanillaShaders.get(relBase + ".fsh");

        String pairedVsh = NonTerrainShaderOptimizer.transform(shaderId, ShaderType.VERTEX, rawVsh, true, false);
        assertSafetyInvariants(pairedVsh, false);
        assertNotEquals(rawVsh, pairedVsh);

        for (boolean fp16 : new boolean[]{false, true}) {
            String pairedFsh = NonTerrainShaderOptimizer.transform(shaderId, ShaderType.FRAGMENT, rawFsh, true, fp16);
            assertSafetyInvariants(pairedFsh, fp16 && expectsNonOitFp16);

            int idx = 0;
            for (Map<String, String> defs : defineVariants) {
                String tag = relBase.replace('/', '_') + "_v" + (idx++) + "_fp16_" + fp16;
                compileAndValidate(tag + "_vs", ShaderType.VERTEX, pairedVsh, includes, defs);
                byte[] fsSpv = compileAndValidate(tag + "_fs", ShaderType.FRAGMENT, pairedFsh, includes, defs);
                boolean isOitVariant = defs.containsKey("OIT_ALPHA_ONLY") || defs.containsKey("OIT_ACCUMULATE");
                if (fp16 && expectsNonOitFp16 && !isOitVariant) {
                    assertSpirvUsesFloat16(fsSpv, tag + "_fs");
                } else {
                    assertSpirvAvoidsFloat16(fsSpv, tag + "_fs");
                }
            }
        }
    }

    private static void assertSafetyInvariants(String glsl, boolean expectFp16) {
        assertFalse(glsl.contains("early_fragment_tests"), "Must never inject early_fragment_tests on Honeykrisp");
        assertFalse(glsl.contains("component ="), "Must never inject component layout qualifier");
        assertFalse(glsl.contains("component="), "Must never inject component layout qualifier");
        if (expectFp16) {
            assertTrue(glsl.contains("GL_EXT_shader_explicit_arithmetic_types_float16"),
                "Expected explicit float16 extension");
        } else {
            assertFalse(glsl.contains("GL_EXT_shader_explicit_arithmetic_types_float16"),
                "Must NOT emit float16 extension when allowFloat16 == false");
            assertFalse(glsl.contains("float16_t"), "Must NOT emit float16_t when allowFloat16 == false");
        }
    }

    private String disassemble(byte[] spv, String label) throws Exception {
        Path p = tempDir.resolve("dis_raw_" + label.replaceAll("[^a-zA-Z0-9_]", "_") + ".spv");
        Files.write(p, spv);
        return runCommand(List.of("spirv-dis", "--no-color", p.toString()));
    }

    private void assertSpirvUsesFloat16(byte[] spv, String label) throws Exception {
        Path p = tempDir.resolve("dis_" + label.replaceAll("[^a-zA-Z0-9_]", "_") + ".spv");
        Files.write(p, spv);
        String dis = runCommand(List.of("spirv-dis", p.toString()));
        assertTrue(dis.contains("OpCapability Float16") && dis.contains("OpTypeFloat 16"),
            "Expected true SPIR-V Float16 ALU for " + label);
    }

    private void assertSpirvAvoidsFloat16(byte[] spv, String label) throws Exception {
        Path p = tempDir.resolve("dis_no16_" + label.replaceAll("[^a-zA-Z0-9_]", "_") + ".spv");
        Files.write(p, spv);
        String dis = runCommand(List.of("spirv-dis", p.toString()));
        assertFalse(dis.contains("OpTypeFloat 16"),
            "Expected strictly FP32 SPIR-V (no OpTypeFloat 16) for " + label);
    }

    private byte[] compileAndValidate(
        String label,
        ShaderType type,
        String glslSource,
        Map<String, String> includes,
        Map<String, String> defines
    ) throws Exception {
        String expanded = inlineIncludes(glslSource, includes);
        String ext = type == ShaderType.VERTEX ? ".vert" : ".frag";
        Path srcFile = tempDir.resolve(label + ext);
        Path spvGlslc = tempDir.resolve(label + "_glslc.spv");
        Path spvGlslang = tempDir.resolve(label + "_glslang.spv");
        Files.writeString(srcFile, expanded, StandardCharsets.UTF_8);

        // 1. glslc --target-env=vulkan1.2 -fauto-bind-uniforms -g -O -Werror
        runGlslc(srcFile, spvGlslc, defines, "-O");

        // 2. spirv-val --target-env vulkan1.2 on glslc output
        runCommand(List.of("spirv-val", "--target-env", "vulkan1.2", spvGlslc.toString()));

        // 3. glslangValidator -V --target-env vulkan1.2 + spirv-val
        List<String> glslangCmd = new ArrayList<>();
        glslangCmd.add("glslangValidator");
        glslangCmd.add("-V");
        glslangCmd.add("--target-env");
        glslangCmd.add("vulkan1.2");
        glslangCmd.add("--auto-map-bindings");
        for (Map.Entry<String, String> d : defines.entrySet()) {
            glslangCmd.add(d.getValue().isEmpty() ? ("-D" + d.getKey()) : ("-D" + d.getKey() + "=" + d.getValue()));
        }
        glslangCmd.add(srcFile.toString());
        glslangCmd.add("-o");
        glslangCmd.add(spvGlslang.toString());
        runCommand(glslangCmd);
        runCommand(List.of("spirv-val", "--target-env", "vulkan1.2", spvGlslang.toString()));

        return Files.readAllBytes(spvGlslc);
    }

    private static void runGlslc(Path srcFile, Path outSpv, Map<String, String> defines, String optFlag) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("glslc");
        cmd.add("--target-env=vulkan1.2");
        cmd.add("-fauto-bind-uniforms");
        cmd.add("-g");
        cmd.add(optFlag);
        cmd.add("-Werror");
        for (Map.Entry<String, String> d : defines.entrySet()) {
            cmd.add(d.getValue().isEmpty() ? ("-D" + d.getKey()) : ("-D" + d.getKey() + "=" + d.getValue()));
        }
        cmd.add(srcFile.toString());
        cmd.add("-o");
        cmd.add(outSpv.toString());
        runCommand(cmd);
    }

    private static String runCommand(List<String> cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = p.waitFor();
        assertEquals(0, code, "Command failed (" + code + "): " + String.join(" ", cmd) + "\n" + output);
        return output;
    }

    private static Map<String, String> optimizedIncludes() {
        Map<String, String> map = new HashMap<>(vanillaIncludes);
        map.put(
            OitShaderOptimizer.INCLUDE_OIT_ADD_TRANSMITTANCE,
            OitShaderOptimizer.transformInclude(
                OitShaderOptimizer.INCLUDE_OIT_ADD_TRANSMITTANCE,
                vanillaIncludes.get(OitShaderOptimizer.INCLUDE_OIT_ADD_TRANSMITTANCE)
            )
        );
        map.put(
            OitShaderOptimizer.INCLUDE_OIT_SAMPLE,
            OitShaderOptimizer.transformInclude(
                OitShaderOptimizer.INCLUDE_OIT_SAMPLE,
                vanillaIncludes.get(OitShaderOptimizer.INCLUDE_OIT_SAMPLE)
            )
        );
        return map;
    }

    private static Map<String, String> oitStageDefines(String stageDefine, boolean alphaOnly, boolean explicitDepth) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("OIT", "");
        m.put("OIT_WAVELET_RANK", "2");
        m.put("OIT_COEFF_COUNT", "8");
        m.put("OIT_COEFF_ATTACHMENT_COUNT", "2");
        m.put("RENDERPEARL_DEPTH_IS_ZERO_TO_ONE", "");
        m.put(stageDefine, "");
        if (alphaOnly) {
            m.put("OIT_ALPHA_ONLY", "");
        }
        if (explicitDepth) {
            m.put("RENDERPEARL_EXPLICIT_DEPTH_INVARIANCE", "");
        }
        return m;
    }

    private static String inlineIncludes(String source, Map<String, String> includes) {
        String current = VanillaShaderFingerprints.normalizeLineEndings(source);
        for (int pass = 0; pass < 8; pass++) {
            Matcher m = INCLUDE_PATTERN.matcher(current);
            if (!m.find()) {
                break;
            }
            StringBuffer sb = new StringBuffer();
            m.reset();
            while (m.find()) {
                String incId = "minecraft:" + m.group(1).trim();
                String incBody = includes.get(incId);
                assertNotNull(incBody, "Unresolved #include: " + incId);
                m.appendReplacement(sb, Matcher.quoteReplacement(VanillaShaderFingerprints.normalizeLineEndings(incBody)));
            }
            m.appendTail(sb);
            current = sb.toString();
        }
        return current;
    }
}
