package org.aurora.borealium.shader;

import com.mojang.renderpearl.api.pipeline.ShaderType;
import net.minecraft.client.renderer.ShaderDefines;
import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.shader2.Shader2Caps;
import org.aurora.borealium.shader2.Shader2PipelineCoordinator;
import org.aurora.borealium.shader2.ShaderPackCompatGuard;
import org.aurora.borealium.shader2.TerrainFp16Optimizer;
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
 * Verification suite for Wave 7A zero-extra-varying texel-space greedy UV packing/unpacking
 * and {@code borealiumLightAndFog16}.
 */
final class GreedyTexelUnpackTest {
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

    @Test
    void exactIntegerTexelOriginRecoveryAcrossAtlasSizesTileSizesAndShrinkBiases() {
        int[] atlasSizes = {256, 512, 1024, 2048, 3072, 4096, 8192, 16384};
        int[] tilePxs = {16, 32, 64};
        int[] subTexels = {4, 16, 256};

        for (int atlas : atlasSizes) {
            float texel = 1.0f / atlas;
            for (int subTexel : subTexels) {
                float shrink = (float) ((1.0 / 32768.0) - (1.0 / atlas) / subTexel);
                for (int tilePx : tilePxs) {
                    for (int px = 0; px <= atlas - tilePx; px++) {
                        float center = (float) ((px + tilePx * 0.5) / atlas);
                        // Replay Sodium CompactChunkVertex.encodeTexture(center, x) for both bias signs
                        for (int biasInt : new int[]{-1, 1}) {
                            int q = (Math.round(center * 32768.0f) + biasInt) & 0x7FFF;
                            int signBit = biasInt >>> 31;
                            float diffuseCoord = q / 32768.0f;
                            float coordBias = (signBit != 0) ? 1.0f : -1.0f;

                            // VS: uvOrLocal = fma(_vert_tex_diffuse_coord_bias, u_TexCoordShrink, _vert_tex_diffuse_coord)
                            float uvOrLocal = Math.fma(coordBias, shrink, diffuseCoord);
                            float tileOriginUV = Math.fma(tilePx * texel, -0.5f, uvOrLocal);
                            int recovered = (int) Math.clamp(Math.rint(tileOriginUV / texel), 0.0, 65535.0);
                            if (recovered != px) {
                                fail("Texel origin mismatch: atlas=" + atlas + " subTexel=" + subTexel
                                    + " tilePx=" + tilePx + " bias=" + biasInt + " expected=" + px
                                    + " recovered=" + recovered);
                            }
                        }
                    }
                }
            }
            // Also verify zero-shrink exact encoding (e.g. unit/synthetic vertices without shrink offset)
            for (int tilePx : tilePxs) {
                for (int px = 0; px <= atlas - tilePx; px += tilePx) {
                    float center = (float) ((px + tilePx * 0.5) / atlas);
                    int q = Math.round(center * 32768.0f) & 0x7FFF;
                    float uvOrLocal = q / 32768.0f;
                    float tileOriginUV = Math.fma(tilePx * texel, -0.5f, uvOrLocal);
                    int recovered = (int) Math.clamp(Math.rint(tileOriginUV / texel), 0.0, 65535.0);
                    assertEquals(px, recovered,
                        "Zero-shrink mismatch: atlas=" + atlas + " tilePx=" + tilePx + " px=" + px);
                }
            }
        }
    }

    @Test
    void packedSignedTilePxDecodesExactlyAndMirroredTexelSpaceUvMatchesReference() {
        for (int sc = 0; sc < 3; sc++) {
            int tilePx = 64 >>> sc;
            for (int face = 0; face < 6; face++) {
                int flipU = (face == 2 || face == 5) ? 1 : 0;
                int flipV = (face != 1) ? 1 : 0;
                int packed = (0x54005400 - sc * 0x04000400) | (flipU << 15) | (flipV << 31);
                assertNotEquals(0, packed, "Zero is reserved for non-greedy quads");

                float expectedU = flipU != 0 ? -tilePx : tilePx;
                float expectedV = flipV != 0 ? -tilePx : tilePx;
                assertEquals(expectedU, Float.float16ToFloat((short) packed));
                assertEquals(expectedV, Float.float16ToFloat((short) (packed >>> 16)));
                assertEquals(expectedU, fallbackDecodeHalf(packed & 0xFFFF));
                assertEquals(expectedV, fallbackDecodeHalf(packed >>> 16));
                assertEquals(tilePx, Math.abs(expectedU));
                assertEquals(tilePx, Math.abs(expectedV));
            }
        }

        // Verify texel-space FMA + max(-signedPx, 0) + clamp([0.5, tilePx - 0.5]) parity across mirrored UVs
        float[] locs = {0.0f, 1e-6f, 0.01f, 0.5f / 64.0f, 0.25f, 0.5f, 0.75f, 1.0f - 0.5f / 64.0f, 0.99999f};
        int[] atlasSizes = {256, 1024, 3072, 4096, 16384};
        for (int atlas : atlasSizes) {
            float texel = 1.0f / atlas;
            for (int tilePx : new int[]{16, 32, 64}) {
                int[] origins = {0, tilePx, (atlas / 2) - tilePx, atlas - tilePx};
                for (int originPx : origins) {
                    float originUV = originPx * texel;
                    float tileSizeUV = tilePx * texel;
                    float halfTexel = 0.5f * texel;
                    for (boolean flip : new boolean[]{false, true}) {
                        float signedPx = flip ? -tilePx : tilePx;
                        for (float loc : locs) {
                            // Reference UV-space formula
                            float refLoc = flip ? (1.0f - loc) : loc;
                            float refClamped = Math.clamp(refLoc * tileSizeUV, halfTexel, tileSizeUV - halfTexel);
                            float refUV = originUV + refClamped;

                            // Wave 7A texel-space formula
                            float flipOffset = Math.max(-signedPx, 0.0f);
                            float localPx = Math.clamp(Math.fma(loc, signedPx, flipOffset), 0.5f, tilePx - 0.5f);
                            float optUV = (originPx + localPx) * texel;

                            assertEquals(refUV, optUV, 1e-6f,
                                "UV mismatch atlas=" + atlas + " tilePx=" + tilePx + " origin=" + originPx
                                    + " flip=" + flip + " loc=" + loc);
                            // Must NEVER bleed past texel centers of the sprite
                            assertTrue(localPx >= 0.5f && localPx <= tilePx - 0.5f);
                        }
                    }
                }
            }
        }
    }

    @Test
    void borealiumLightAndFog16MatchesStandardMixWithinFp16Tolerance() {
        float[] texels = {0.0f, 1.0f / 255.0f, 0.25f, 0.5f, 0.75f, 254.0f / 255.0f, 1.0f};
        float[] lights = {0.0f, 0.2f, 0.5f, 0.85f, 1.0f};
        float[] fogBlends = {0.0f, 0.05f, 0.5f, 0.95f, 1.0f};
        float[] fogCols = {0.0f, 0.45f, 0.82f, 1.0f};

        for (float t : texels) {
            float t16 = Float.float16ToFloat(Float.floatToFloat16(t));
            for (float l : lights) {
                for (float fb : fogBlends) {
                    for (float fc : fogCols) {
                        float stdMix = (t16 * l) * (1.0f - fb) + fc * fb;
                        float rearranged = t16 * (l * (1.0f - fb)) + fc * fb;
                        assertEquals(stdMix, rearranged, 1e-6f,
                            "borealiumLightAndFog16 mismatch for t=" + t + " l=" + l + " fb=" + fb + " fc=" + fc);
                    }
                }
            }
        }
    }

    @Test
    void allGreedyVariantsCompileWithZeroExtraVaryingsAcrossFp32Fp16AndLegacyToggle() throws Exception {
        Shader2Caps.setShaderFloat16ForTesting(true);
        String rawVsh = readClasspathText("/assets/sodium/shaders/blocks/block_layer_opaque.vsh");
        String rawFsh = readClasspathText("/assets/sodium/shaders/blocks/block_layer_opaque.fsh");

        record Variant(String name, ShaderDefines defines, boolean expectFp16, boolean expectDiscard) {}
        List<Variant> variants = List.of(
            new Variant("SOLID_NOFADE_HWFAST_PVFOG", greedyDefines(BorealiumShaderOptimizer.DEFINE_FADE_NONE,
                BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST, BorealiumShaderOptimizer.DEFINE_FOG_PER_VERTEX, false, false), true, false),
            new Variant("CUTOUT05_NOFADE_HWFAST_PVFOG", greedyDefines(BorealiumShaderOptimizer.DEFINE_FADE_NONE,
                BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST, BorealiumShaderOptimizer.DEFINE_FOG_PER_VERTEX, true, false), true, true),
            new Variant("SOLID_NOFADE_EXACT_PERPIXEL", greedyDefines(BorealiumShaderOptimizer.DEFINE_FADE_NONE,
                BorealiumShaderOptimizer.DEFINE_EXACT_NEAREST, null, false, false), true, false),
            new Variant("CUTOUT05_NOFADE_RGSS_FOGOFF", greedyDefines(BorealiumShaderOptimizer.DEFINE_FADE_NONE,
                BorealiumShaderOptimizer.DEFINE_USE_RGSS, BorealiumShaderOptimizer.DEFINE_FOG_DISABLED, true, false), true, true),
            new Variant("SOLID_BAYER_HWFAST_PVFOG", greedyDefines(BorealiumShaderOptimizer.DEFINE_FADE_BAYER,
                BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST, BorealiumShaderOptimizer.DEFINE_FOG_PER_VERTEX, false, false), true, true),
            new Variant("CUTOUT05_BAYER_EXACT_PERPIXEL", greedyDefines(BorealiumShaderOptimizer.DEFINE_FADE_BAYER,
                BorealiumShaderOptimizer.DEFINE_EXACT_NEAREST, null, true, false), true, true),
            new Variant("SOLID_FADEFOG_HWFAST_PERPIXEL", greedyDefines(BorealiumShaderOptimizer.DEFINE_FADE_FOG,
                BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST, null, false, false), true, false),
            new Variant("CUTOUT05_FADEFOG_HWFAST_FOGOFF", greedyDefines(BorealiumShaderOptimizer.DEFINE_FADE_FOG,
                BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST, BorealiumShaderOptimizer.DEFINE_FOG_DISABLED, true, false), true, true),
            new Variant("TRANSLUCENT_FADEFOG_HWFAST_PVFOG", ShaderDefines.builder()
                .define("USE_FOG")
                .define("ALPHA_CUTOUT", "0.01")
                .define(BorealiumShaderOptimizer.DEFINE_V3)
                .define(BorealiumShaderOptimizer.DEFINE_FADE_FOG)
                .define(BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST)
                .define(BorealiumShaderOptimizer.DEFINE_FOG_PER_VERTEX)
                .define(BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED)
                .build(), true, true),
            new Variant("OIT_ACCUMULATE_FADEFOG", greedyDefines(BorealiumShaderOptimizer.DEFINE_FADE_FOG,
                BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST, null, true, true), false, true)
        );

        for (boolean texelUnpack : new boolean[]{true, false}) {
            BorealiumShaderOptimizer.setGreedyTexelUnpackForTesting(texelUnpack);
            String modeTag = texelUnpack ? "W7A_ON" : "W7A_OFF";

            for (Variant v : variants) {
                String label = modeTag + "_" + v.name();
                String vsh = BorealiumShaderTransformer.transform(
                    BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, rawVsh, ShaderType.VERTEX, v.defines());
                String fsh = BorealiumShaderTransformer.transform(
                    BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, rawFsh, ShaderType.FRAGMENT, v.defines());

                assertEquals(texelUnpack, vsh.contains("#define BOREALIUM_GREEDY_TEXEL_UNPACK 1"),
                    label + ": VS toggle define mismatch");
                assertEquals(texelUnpack, fsh.contains("#define BOREALIUM_GREEDY_TEXEL_UNPACK 1"),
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

                // Also verify OpenGL 4.5 SPIR-V compilation (no Vulkan-only leaks)
                Path glFsSpv = dir.resolve("terrain.gl.frag.spv");
                runCmd(buildGlslangCmd(false, v.defines(), fsFile, glFsSpv));
                runCmd(List.of("spirv-val", "--target-env", "opengl4.5", glFsSpv.toString()));

                String vsDis = runCmd(List.of("spirv-dis", "--no-color", vsSpv.toString()));
                String fsDis = runCmd(List.of("spirv-dis", "--no-color", fsSpv.toString()));

                // ZERO extra varyings invariant: exactly v_PackedMeta (loc 3) + v_PackedOrigin (loc 4)
                assertTrue(vsDis.contains("\"v_PackedMeta\""), label + ": VS must keep v_PackedMeta");
                assertTrue(vsDis.contains("\"v_PackedOrigin\""), label + ": VS must keep v_PackedOrigin");
                assertTrue(fsDis.contains("\"v_PackedMeta\""), label + ": FS must keep v_PackedMeta");
                assertTrue(fsDis.contains("\"v_PackedOrigin\""), label + ": FS must keep v_PackedOrigin");
                assertFalse(vsDis.contains("\"v_TileOrigin\""), label + ": must NOT add v_TileOrigin varying");
                assertFalse(vsDis.contains("\"v_TileScale\""), label + ": must NOT add v_TileScale varying");
                assertFalse(vsDis.contains("Location 5"), label + ": must NOT allocate varying Location 5");
                assertFalse(fsDis.contains("Location 5"), label + ": must NOT allocate varying Location 5");

                // TerrainFp16Optimizer chain check
                String fp16Fsh = Shader2PipelineCoordinator.transformShader(
                    BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, fsh, ShaderType.FRAGMENT, v.defines());
                if (v.expectFp16()) {
                    assertNotEquals(fsh, fp16Fsh, label + ": expected FP16 transform");
                    assertTrue(fp16Fsh.contains("borealiumLightAndFog16("), label + ": expected borealiumLightAndFog16");
                    Path fp16File = Files.writeString(dir.resolve("terrain.fp16.frag"), resolveIncludes(fp16Fsh));
                    Path fp16Spv = dir.resolve("terrain.fp16.frag.spv");
                    runCmd(buildGlslcCmd(v.defines(), fp16File, fp16Spv));
                    runCmd(List.of("spirv-val", "--target-env", "vulkan1.2", fp16Spv.toString()));

                    String fp16Dis = runCmd(List.of("spirv-dis", "--no-color", fp16Spv.toString()));
                    assertTrue(fp16Dis.contains("OpCapability Float16"), label + ": FP16 must emit OpCapability Float16");
                    assertFalse(fp16Dis.contains("%v2half"), label + ": UV/derivative math must stay FP32");
                    assertFalse(fp16Dis.contains("Location 5"), label + ": FP16 FS must NOT allocate varying Location 5");
                    if (!v.expectDiscard()) {
                        assertFalse(fp16Dis.contains("OpKill") || fp16Dis.contains("OpDemoteToHelperInvocation"),
                            label + ": SOLID NO_FADE FP16 must emit ZERO discard");
                    }
                    // Verify Tier-1 + Tier-2 spirv-opt passes cleanly
                    byte[] spvBytes = Files.readAllBytes(fp16Spv);
                    TerrainSpirvOptimizer.OptimizationResult opt = TerrainSpirvOptimizer.optimize(
                        BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, ShaderType.FRAGMENT, v.defines(), fp16Fsh, spvBytes);
                    assertFalse(opt.degraded(), label + ": TerrainSpirvOptimizer must not degrade");
                    assertTrue(TerrainSpirvOptimizer.validateWithSpirvVal(opt.bytes()),
                        label + ": post-opt FP16 SPIR-V must pass spirv-val");
                } else {
                    assertEquals(fsh, fp16Fsh, label + ": OIT must stay strictly FP32");
                }
            }
        }
    }

    @Test
    void greedyTexelUnpackSlashesBlock1SpirvAluAndPartitionsCacheStamp() throws Exception {
        Shader2Caps.setShaderFloat16ForTesting(true);
        String rawFsh = readClasspathText("/assets/sodium/shaders/blocks/block_layer_opaque.fsh");

        // Cache stamp must partition ON vs OFF cleanly
        BorealiumShaderOptimizer.setGreedyTexelUnpackForTesting(true);
        int maskOn = Shader2PipelineCoordinator.computeCacheStampMask(
            BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, ShaderType.FRAGMENT, ShaderDefines.EMPTY, null);
        BorealiumShaderOptimizer.setGreedyTexelUnpackForTesting(false);
        int maskOff = Shader2PipelineCoordinator.computeCacheStampMask(
            BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, ShaderType.FRAGMENT, ShaderDefines.EMPTY, null);
        assertNotEquals(0, maskOn & Shader2PipelineCoordinator.STAMP_BIT_GREEDY_TEXEL_UNPACK);
        assertEquals(0, maskOff & Shader2PipelineCoordinator.STAMP_BIT_GREEDY_TEXEL_UNPACK);
        assertNotEquals(maskOn, maskOff, "Toggling greedyTexelUnpack must partition cache stamp");

        // Measure optimized SPIR-V instruction counts in the greedy block (before OpImageSampleExplicitLod)
        for (boolean cutout : new boolean[]{false, true}) {
            ShaderDefines defs = greedyDefines(
                BorealiumShaderOptimizer.DEFINE_FADE_NONE,
                BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST,
                BorealiumShaderOptimizer.DEFINE_FOG_PER_VERTEX,
                cutout,
                false
            );
            String passName = cutout ? "CUTOUT_NOFADE_PVFOG" : "SOLID_NOFADE_PVFOG";

            BorealiumShaderOptimizer.setGreedyTexelUnpackForTesting(false);
            Block1Stats before = compileAndMeasureGreedyBlock(passName + "_BEFORE", rawFsh, defs);

            BorealiumShaderOptimizer.setGreedyTexelUnpackForTesting(true);
            Block1Stats after = compileAndMeasureGreedyBlock(passName + "_AFTER", rawFsh, defs);

            assertTrue(after.block1Alu() < before.block1Alu() * 0.65,
                passName + ": expected >=35% block1 ALU reduction (before=" + before.block1Alu()
                    + ", after=" + after.block1Alu() + ")");
            assertTrue(after.block1Total() < before.block1Total() * 0.70,
                passName + ": expected >=30% block1 total instruction reduction (before=" + before.block1Total()
                    + ", after=" + after.block1Total() + ")");
            // Must NOT load u_TexCoordShrink (member 7 of u_Globals) in the fragment shader under W7A
            assertTrue(before.disassembly().contains("OpAccessChain %_ptr_Uniform_v2float %_ %int_7"),
                passName + ": legacy pre-7A FS should load u_TexCoordShrink (u_Globals member 7)");
            assertFalse(after.disassembly().contains("OpAccessChain %_ptr_Uniform_v2float %_ %int_7"),
                passName + ": W7A FS must eliminate u_TexCoordShrink loads");
            System.out.printf("[W7A SPIR-V] %s: block1 total %d -> %d (%.1f%%), block1 ALU %d -> %d (%.1f%%), shader total ALU %d -> %d%n",
                passName,
                before.block1Total(), after.block1Total(),
                100.0 * (before.block1Total() - after.block1Total()) / before.block1Total(),
                before.block1Alu(), after.block1Alu(),
                100.0 * (before.block1Alu() - after.block1Alu()) / before.block1Alu(),
                before.totalAlu(), after.totalAlu());
        }
    }

    private record Block1Stats(int block1Total, int block1Alu, int totalAlu, String disassembly) {}

    private Block1Stats compileAndMeasureGreedyBlock(String label, String rawFsh, ShaderDefines defs) throws Exception {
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

        // Extract the greedy basic block containing OpImageSampleExplicitLod (up to and excluding the sample)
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
        int totalAlu = (int) dis.lines().filter(l -> SPIRV_ALU_INSTR.matcher(l).find()).count();
        return new Block1Stats(block1Total, block1Alu, totalAlu, dis);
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

    private static float fallbackDecodeHalf(int half) {
        return Float.intBitsToFloat(((half & 0x8000) << 16) | (((half & 0x7FFF) << 13) + 0x38000000));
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
        try (InputStream is = GreedyTexelUnpackTest.class.getResourceAsStream(resource)) {
            assertNotNull(is, "Missing classpath resource: " + resource);
            return new String(is.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        }
    }
}
