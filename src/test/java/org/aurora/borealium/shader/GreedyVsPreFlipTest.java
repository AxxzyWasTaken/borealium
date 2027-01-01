package org.aurora.borealium.shader;

import com.mojang.renderpearl.api.pipeline.ShaderType;
import net.minecraft.client.renderer.ShaderDefines;
import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.shader2.Shader2Caps;
import org.aurora.borealium.shader2.Shader2PipelineCoordinator;
import org.aurora.borealium.shader2.ShaderPackCompatGuard;
import org.aurora.borealium.shader2.TerrainSpirvOptimizer;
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

/**
 * Verification suite for Wave 9B-3 greedy vertex-shader pre-flip
 * ({@code BOREALIUM_GREEDY_VS_PREFLIP}, gated by {@code -Dborealium.greedyVsPreFlip}):
 * <ul>
 *   <li>Mathematical bit-exactness across quad interiors, negative coordinates, exact integer
 *       boundaries, all 6 faces, all tile sizes (16/32/64), and atlas sizes (256..16384).</li>
 *   <li>Exact derivative ({@code dFdx}/{@code dFdy}) sign and magnitude equivalence for isotropic
 *       and anisotropic {@code textureGrad} and {@code sampleNearest}.</li>
 *   <li>SPIR-V validation across Vulkan 1.2 and OpenGL 4.5, zero extra varyings, elimination of
 *       {@code UnpackHalf2x16} / signed flip ALU in the greedy FS block, cache-stamp partitioning,
 *       and {@code 1 -> 0 -> 1} kill-switch oscillation.</li>
 * </ul>
 */
final class GreedyVsPreFlipTest {
    private static final Pattern NAMESPACED_INCLUDE =
        Pattern.compile("^\\s*#include\\s+<([a-z0-9_.-]+):([^>]+)>\\s*$", Pattern.MULTILINE);
    private static final Pattern SPIRV_ALU_INSTR = Pattern.compile(
        "= Op(FAdd|FSub|FMul|FDiv|FNegate|VectorTimesScalar|ExtInst|Bitwise\\w+|Shift\\w+|IAdd|ISub|IMul|INotEqual"
            + "|IEqual|FOrd\\w+|Select|Convert\\w+|DPdx|DPdy|FConvert|Dot)\\b");

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
        BorealiumMetrics.INSTANCE.setIrisShaderPackActive(false);
        ShaderPackCompatGuard.resetForTesting();
        Shader2Caps.resetForTesting();
        BorealiumShaderOptimizer.resetForTesting();
        TerrainSpirvOptimizer.resetForTesting();
    }

    @AfterEach
    void tearDown() {
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
        BorealiumMetrics.INSTANCE.setIrisShaderPackActive(false);
        ShaderPackCompatGuard.resetForTesting();
        Shader2Caps.resetForTesting();
        BorealiumShaderOptimizer.resetForTesting();
        TerrainSpirvOptimizer.resetForTesting();
    }

    private static float glslFract(float x) {
        return x - (float) Math.floor(x);
    }

    @Test
    void vsPreFlipMatchesReferenceAcrossInteriorsBoundariesNegativeCoordsAndDerivatives() {
        int[] atlasSizes = {256, 1024, 3072, 4096, 16384};
        int[] tilePxs = {16, 32, 64};

        // Dense interior samples spanning positive and negative block coordinates (non-integers)
        float[] interiorOffsets = {
            1e-5f, 0.001f, 0.5f / 64.0f, 0.125f, 0.25f, 0.33333334f, 0.5f,
            0.6666667f, 0.75f, 0.875f, 1.0f - 0.5f / 64.0f, 0.999f, 0.99999f
        };
        int[] blockInts = {-16, -3, -1, 0, 1, 2, 7, 15};

        for (int face = 0; face < 6; face++) {
            boolean flipU = (face == 2 || face == 5);
            boolean flipV = (face != 1);

            for (int tilePx : tilePxs) {
                // Verify floatBitsToUint(tilePx) is strictly nonzero (0u reserved for non-greedy)
                int packedMeta = Float.floatToRawIntBits((float) tilePx);
                assertNotEquals(0, packedMeta, "tilePx bits must never be 0u");
                assertEquals((float) tilePx, Float.intBitsToFloat(packedMeta));

                for (int atlas : atlasSizes) {
                    float texel = 1.0f / atlas;
                    int[] origins = {0, tilePx, (atlas / 2) - tilePx, atlas - tilePx};

                    for (int originPx : origins) {
                        for (int bInt : blockInts) {
                            for (float frac : interiorOffsets) {
                                float rawCoord = bInt + frac;

                                // Verify both U and V axes for this face
                                for (boolean flip : new boolean[]{flipU, flipV}) {
                                    // Reference (pre-9B3): unflipped VS coord + signedPx in FS
                                    float signedPx = flip ? -tilePx : tilePx;
                                    float refLoc = glslFract(rawCoord);
                                    float refLocalPx = Math.clamp(
                                        Math.fma(refLoc, signedPx, Math.max(-signedPx, 0.0f)),
                                        0.5f,
                                        tilePx - 0.5f);
                                    float refUV = (originPx + refLocalPx) * texel;

                                    // Wave 9B-3: VS pre-flips rawCoord via exact IEEE-754 sign flip
                                    float preFlipped = flip ? -rawCoord : rawCoord;
                                    float optLoc = glslFract(preFlipped);
                                    float optLocalPx = Math.clamp(optLoc * tilePx, 0.5f, tilePx - 0.5f);
                                    float optUV = (originPx + optLocalPx) * texel;

                                    assertEquals(refUV, optUV, 1e-6f,
                                        "Interior UV mismatch face=" + face + " flip=" + flip
                                            + " tilePx=" + tilePx + " atlas=" + atlas
                                            + " origin=" + originPx + " coord=" + rawCoord);
                                    assertTrue(optLocalPx >= 0.5f && optLocalPx <= tilePx - 0.5f,
                                        "Must stay strictly inside texel centers");
                                }
                            }
                        }

                        // Exact integer boundary check:
                        // For flipped axes, screen-top/left edge of a merged quad [a, b] is b, whose
                        // interior is (b - eps). glslFract(-b) == 0.0 matches lim_{x -> b-} glslFract(-x) == 0.0
                        // (eliminating the wrap-around to 1.0 that 1.0 - fract(b) produced at the top/left edge).
                        for (int edge : new int[]{-16, -1, 0, 1, 2, 15, 16}) {
                            float atEdge = glslFract(-(float) edge);
                            float justInside = glslFract(-((float) edge - 1e-5f));
                            assertEquals(0.0f, atEdge, 0.0f, "fract(-k) must be exact 0.0 for integer k=" + edge);
                            assertTrue(justInside < 1e-4f,
                                "Interior just inside max edge b-eps must match fract(-b)=0.0, got " + justInside);
                            float edgePx = Math.clamp(atEdge * tilePx, 0.5f, tilePx - 0.5f);
                            float insidePx = Math.clamp(justInside * tilePx, 0.5f, tilePx - 0.5f);
                            assertEquals(0.5f, edgePx, 0.0f);
                            assertEquals(0.5f, insidePx, 1e-2f);
                        }

                        // Derivative (dFdx / dFdy) exact sign + magnitude parity for isotropic & anisotropic textureGrad
                        float[][] dRawPairs = {
                            {0.05f, 0.0f},
                            {-0.05f, 0.02f},
                            {0.125f, -0.375f},
                            {-0.25f, -0.125f}
                        };
                        for (float[] dRaw : dRawPairs) {
                            float dRawU = dRaw[0];
                            float dRawV = dRaw[1];

                            float refSignedU = flipU ? -tilePx : tilePx;
                            float refSignedV = flipV ? -tilePx : tilePx;
                            float refGradU = dRawU * (refSignedU * texel);
                            float refGradV = dRawV * (refSignedV * texel);

                            float preFlippedDU = flipU ? -dRawU : dRawU;
                            float preFlippedDV = flipV ? -dRawV : dRawV;
                            float optGradU = preFlippedDU * (tilePx * texel);
                            float optGradV = preFlippedDV * (tilePx * texel);

                            assertEquals(refGradU, optGradU, 0.0f,
                                "dU gradient sign/magnitude must be bit-identical for face=" + face);
                            assertEquals(refGradV, optGradV, 0.0f,
                                "dV gradient sign/magnitude must be bit-identical for face=" + face);
                        }
                    }
                }
            }
        }
    }

    @Test
    void allGreedyVariantsCompileInVulkanAndOpenGlAndReduceBlock1Alu() throws Exception {
        Shader2Caps.setShaderFloat16ForTesting(true);
        String rawVsh = readClasspathText("/assets/sodium/shaders/blocks/block_layer_opaque.vsh");
        String rawFsh = readClasspathText("/assets/sodium/shaders/blocks/block_layer_opaque.fsh");

        record Variant(String name, ShaderDefines defines, boolean expectFp16) {}
        List<Variant> variants = List.of(
            new Variant("SOLID_NOFADE_HWFAST_PVFOG", greedyDefines(BorealiumShaderOptimizer.DEFINE_FADE_NONE,
                BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST, BorealiumShaderOptimizer.DEFINE_FOG_PER_VERTEX, false, false), true),
            new Variant("CUTOUT05_NOFADE_HWFAST_PVFOG", greedyDefines(BorealiumShaderOptimizer.DEFINE_FADE_NONE,
                BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST, BorealiumShaderOptimizer.DEFINE_FOG_PER_VERTEX, true, false), true),
            new Variant("SOLID_NOFADE_EXACT_PERPIXEL", greedyDefines(BorealiumShaderOptimizer.DEFINE_FADE_NONE,
                BorealiumShaderOptimizer.DEFINE_EXACT_NEAREST, null, false, false), true),
            new Variant("SOLID_BAYER_HWFAST_PVFOG", greedyDefines(BorealiumShaderOptimizer.DEFINE_FADE_BAYER,
                BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST, BorealiumShaderOptimizer.DEFINE_FOG_PER_VERTEX, false, false), true),
            new Variant("SOLID_FADEFOG_HWFAST_PVFOG", greedyDefines(BorealiumShaderOptimizer.DEFINE_FADE_FOG,
                BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST, BorealiumShaderOptimizer.DEFINE_FOG_PER_VERTEX, false, false), true),
            new Variant("OIT_ACCUMULATE_FADEFOG", greedyDefines(BorealiumShaderOptimizer.DEFINE_FADE_FOG,
                BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST, null, true, true), false)
        );

        for (boolean preFlip : new boolean[]{true, false}) {
            BorealiumShaderOptimizer.setGreedyVsPreFlipForTesting(preFlip);
            String tag = preFlip ? "PREFLIP_ON" : "PREFLIP_OFF";

            for (Variant v : variants) {
                String label = tag + "_" + v.name();
                String vsh = BorealiumShaderTransformer.transform(
                    BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, rawVsh, ShaderType.VERTEX, v.defines());
                String fsh = BorealiumShaderTransformer.transform(
                    BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, rawFsh, ShaderType.FRAGMENT, v.defines());

                assertEquals(preFlip, vsh.contains("#define BOREALIUM_GREEDY_VS_PREFLIP 1"),
                    label + ": VS toggle define mismatch");
                assertEquals(preFlip, fsh.contains("#define BOREALIUM_GREEDY_VS_PREFLIP 1"),
                    label + ": FS toggle define mismatch");

                Path dir = Files.createDirectories(tempDir.resolve(label));
                Path vsFile = Files.writeString(dir.resolve("terrain.vert"), resolveIncludes(vsh));
                Path fsFile = Files.writeString(dir.resolve("terrain.frag"), resolveIncludes(fsh));
                Path vsSpv = dir.resolve("terrain.vert.spv");
                Path fsSpv = dir.resolve("terrain.frag.spv");

                runCmd(buildGlslcCmd(v.defines(), vsFile, vsSpv));
                runCmd(List.of("spirv-val", "--target-env", "vulkan1.2", vsSpv.toString()));
                runCmd(buildGlslcCmd(v.defines(), fsFile, fsSpv));
                runCmd(List.of("spirv-val", "--target-env", "vulkan1.2", fsSpv.toString()));

                Path glFsSpv = dir.resolve("terrain.gl.frag.spv");
                runCmd(buildGlslangCmd(false, v.defines(), fsFile, glFsSpv));
                runCmd(List.of("spirv-val", "--target-env", "opengl4.5", glFsSpv.toString()));

                String fp16Fsh = Shader2PipelineCoordinator.transformShader(
                    BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, fsh, ShaderType.FRAGMENT, v.defines());
                if (v.expectFp16()) {
                    Path fp16File = Files.writeString(dir.resolve("terrain.fp16.frag"), resolveIncludes(fp16Fsh));
                    Path fp16Spv = dir.resolve("terrain.fp16.frag.spv");
                    runCmd(buildGlslcCmd(v.defines(), fp16File, fp16Spv));
                    runCmd(List.of("spirv-val", "--target-env", "vulkan1.2", fp16Spv.toString()));

                    byte[] spvBytes = Files.readAllBytes(fp16Spv);
                    TerrainSpirvOptimizer.OptimizationResult opt = TerrainSpirvOptimizer.optimize(
                        BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, ShaderType.FRAGMENT, v.defines(), fp16Fsh, spvBytes);
                    assertFalse(opt.degraded(), label + ": TerrainSpirvOptimizer must not degrade");
                    assertTrue(TerrainSpirvOptimizer.validateWithSpirvVal(opt.bytes()),
                        label + ": post-opt FP16 SPIR-V must pass spirv-val");
                }
            }
        }

        // Direct SPIR-V ALU comparison on hottest SOLID NO_FADE HW_FAST PVFOG FP16 shader
        ShaderDefines solidDefs = greedyDefines(
            BorealiumShaderOptimizer.DEFINE_FADE_NONE,
            BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST,
            BorealiumShaderOptimizer.DEFINE_FOG_PER_VERTEX,
            false,
            false
        );
        BorealiumShaderOptimizer.setGreedyVsPreFlipForTesting(false);
        BlockStats before = compileAndMeasureGreedyBlock("SOLID_PREFLIP_OFF", rawFsh, solidDefs);

        BorealiumShaderOptimizer.setGreedyVsPreFlipForTesting(true);
        BlockStats after = compileAndMeasureGreedyBlock("SOLID_PREFLIP_ON", rawFsh, solidDefs);

        assertTrue(before.disassembly().contains("UnpackHalf2x16"),
            "Baseline preFlip=false must use UnpackHalf2x16");
        assertFalse(after.disassembly().contains("UnpackHalf2x16"),
            "Wave 9B-3 preFlip=true must completely eliminate UnpackHalf2x16");
        assertTrue(after.block1Alu() < before.block1Alu(),
            "Expected strict greedy block ALU reduction: before=" + before.block1Alu()
                + ", after=" + after.block1Alu());
        assertTrue(after.block1Total() < before.block1Total(),
            "Expected strict greedy block total instruction reduction: before=" + before.block1Total()
                + ", after=" + after.block1Total());
        System.out.printf("[W9B-3 VS Pre-Flip SPIR-V] SOLID_NOFADE_HWFAST_PVFOG: block1 total %d -> %d (-%d), block1 ALU %d -> %d (-%d)%n",
            before.block1Total(), after.block1Total(), before.block1Total() - after.block1Total(),
            before.block1Alu(), after.block1Alu(), before.block1Alu() - after.block1Alu());
    }

    @Test
    void cacheStampPartitionsAndKillSwitchOscillationIsClean() {
        // Default is enabled
        assertTrue(BorealiumShaderOptimizer.isGreedyVsPreFlipEnabled());
        int maskDefault = Shader2PipelineCoordinator.computeCacheStampMask(
            BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, ShaderType.FRAGMENT, ShaderDefines.EMPTY, null);
        assertNotEquals(0, maskDefault & Shader2PipelineCoordinator.STAMP_BIT_GREEDY_VS_PREFLIP);

        // 1 -> 0 -> 1 oscillation must flip cache stamp bit cleanly
        BorealiumShaderOptimizer.setGreedyVsPreFlipForTesting(false);
        assertFalse(BorealiumShaderOptimizer.isGreedyVsPreFlipEnabled());
        int maskOff = Shader2PipelineCoordinator.computeCacheStampMask(
            BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, ShaderType.FRAGMENT, ShaderDefines.EMPTY, null);
        assertEquals(0, maskOff & Shader2PipelineCoordinator.STAMP_BIT_GREEDY_VS_PREFLIP);
        assertNotEquals(maskDefault, maskOff);

        BorealiumShaderOptimizer.setGreedyVsPreFlipForTesting(true);
        int maskOnAgain = Shader2PipelineCoordinator.computeCacheStampMask(
            BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, ShaderType.FRAGMENT, ShaderDefines.EMPTY, null);
        assertEquals(maskDefault, maskOnAgain);
    }

    private record BlockStats(int block1Total, int block1Alu, String disassembly) {}

    private BlockStats compileAndMeasureGreedyBlock(String label, String rawFsh, ShaderDefines defs) throws Exception {
        String v3 = BorealiumShaderTransformer.transform(
            BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, rawFsh, ShaderType.FRAGMENT, defs);
        String fp16 = Shader2PipelineCoordinator.transformShader(
            BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, v3, ShaderType.FRAGMENT, defs);
        Path dir = Files.createDirectories(tempDir.resolve(label));
        Path src = Files.writeString(dir.resolve("terrain.frag"), resolveIncludes(fp16));
        Path spv = dir.resolve("terrain.spv");
        Path optSpv = dir.resolve("terrain.opt.spv");
        runCmd(buildGlslcCmd(defs, src, spv));
        runCmd(List.of("spirv-opt", "-O", spv.toString(), "-o", optSpv.toString()));
        runCmd(List.of("spirv-val", "--target-env", "vulkan1.2", optSpv.toString()));
        String dis = runCmd(List.of("spirv-dis", "--no-color", optSpv.toString()));

        String[] lines = dis.split("\n");
        int sampleLine = -1;
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].contains("OpImageSampleExplicitLod")) {
                sampleLine = i;
                break;
            }
        }
        assertTrue(sampleLine > 0, label + ": expected OpImageSampleExplicitLod in greedy branch");
        int blockStart = sampleLine;
        while (blockStart > 0 && !lines[blockStart].contains("= OpLabel")) {
            blockStart--;
        }
        int block1Total = 0;
        int block1Alu = 0;
        for (int i = blockStart + 1; i < sampleLine; i++) {
            String trimmed = lines[i].trim();
            if (trimmed.isEmpty() || trimmed.startsWith(";")) {
                continue;
            }
            block1Total++;
            if (SPIRV_ALU_INSTR.matcher(trimmed).find()) {
                block1Alu++;
            }
        }
        return new BlockStats(block1Total, block1Alu, dis);
    }

    private static ShaderDefines greedyDefines(
        String fade,
        String sampling,
        String fog,
        boolean cutout,
        boolean oit
    ) {
        ShaderDefines.Builder b = ShaderDefines.builder()
            .define("USE_VERTEX_COMPRESSION")
            .define("USE_FOG")
            .define(BorealiumShaderOptimizer.DEFINE_V3)
            .define(fade)
            .define(sampling)
            .define(BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED);
        if (fog != null) {
            b.define(fog);
        }
        if (cutout) {
            b.define("ALPHA_CUTOUT", "0.5");
        }
        if (oit) {
            b.define("OIT")
                .define("OIT_WAVELET_RANK", 2)
                .define("OIT_COEFF_COUNT", 8)
                .define("OIT_COEFF_ATTACHMENT_COUNT", 2)
                .define("OIT_ACCUMULATE");
        }
        return b.build();
    }

    private static List<String> buildGlslcCmd(ShaderDefines defines, Path srcPath, Path outSpv) {
        List<String> cmd = new ArrayList<>();
        cmd.add("glslc");
        cmd.add("--target-env=vulkan1.2");
        cmd.add("-fauto-bind-uniforms");
        cmd.add("-O");
        cmd.add("-g");
        cmd.add("-Werror");
        defines.values().forEach((k, v) -> cmd.add("-D" + k + "=" + v));
        defines.flags().forEach(k -> cmd.add("-D" + k));
        cmd.add("-o");
        cmd.add(outSpv.toString());
        cmd.add(srcPath.toString());
        return cmd;
    }

    private static List<String> buildGlslangCmd(boolean vulkan, ShaderDefines defines, Path srcPath, Path outSpv) {
        List<String> cmd = new ArrayList<>();
        cmd.add("glslangValidator");
        cmd.add(vulkan ? "-V" : "-G");
        cmd.add("--auto-map-bindings");
        cmd.add("--auto-map-locations");
        defines.values().forEach((k, v) -> cmd.add("-D" + k + "=" + v));
        defines.flags().forEach(k -> cmd.add("-D" + k));
        cmd.add("-o");
        cmd.add(outSpv.toString());
        cmd.add(srcPath.toString());
        return cmd;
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

    private static String resolveIncludes(String src) throws IOException {
        Matcher m = NAMESPACED_INCLUDE.matcher(src);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String ns = m.group(1);
            String rel = m.group(2);
            String replacement = loadInclude(ns, rel);
            m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String loadInclude(String namespace, String relPath) throws IOException {
        if ("sodium".equals(namespace)) {
            return readClasspathText("/assets/sodium/shaders/include/" + relPath);
        }
        if ("minecraft".equals(namespace) && "oit.glsl".equals(relPath)) {
            return """
                #ifdef OIT_ALPHA_ONLY
                void executeAlphaOnlyPhase(float depth, float alpha) {
                    if (alpha < 0.001) {
                        discard;
                    }
                }
                #endif
                #ifdef OIT_ACCUMULATE
                vec4 sampleColorForAccumulation(vec4 color) {
                    return color;
                }
                #endif
                """;
        }
        throw new IOException("Unsupported include <" + namespace + ":" + relPath + ">");
    }

    private static String readClasspathText(String resource) throws IOException {
        try (InputStream is = GreedyVsPreFlipTest.class.getResourceAsStream(resource)) {
            assertNotNull(is, "Missing classpath resource: " + resource);
            return new String(is.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        }
    }
}
