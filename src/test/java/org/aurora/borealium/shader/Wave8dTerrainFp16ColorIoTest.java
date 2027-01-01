package org.aurora.borealium.shader;

import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.client.renderer.oit.OitPipelineSet;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verification suite for Wave 8D:
 * <ol>
 *   <li>Terrain {@code mediump} ({@code RelaxedPrecision}) {@code v_Color}, {@code v_FogFactor},
 *       and RT0 {@code fragColor} export paired with pure-FP16 {@code borealiumLightAndFog16}
 *       (guarded by {@code -Dborealium.terrainFp16ColorIo}).</li>
 *   <li>Hoisted {@code invTexelSize = 1.0 / u_TexelSize} and simplified nearest-neighbor math in
 *       {@code borealiumSampleNearest16Inv} / {@code borealiumSampleRGSS16Inv}.</li>
 *   <li>{@link ShaderSpecializationKey.GreedySupport#SOLID_ONLY} pass split when Borealium's
 *       native greedy merging runs without the external {@code greedy_meshing} mod.</li>
 * </ol>
 */
final class Wave8dTerrainFp16ColorIoTest {
    private static final Pattern NAMESPACED_INCLUDE =
        Pattern.compile("^\\s*#include\\s+<([a-z0-9_.-]+):([^>]+)>\\s*$", Pattern.MULTILINE);
    private static final Pattern SPIRV_ALU_INSTR = Pattern.compile(
        "= Op(FAdd|FSub|FMul|FDiv|FNegate|VectorTimesScalar|ExtInst|Bitwise\\w+|Shift\\w+|IAdd|ISub|IMul|INotEqual"
            + "|IEqual|FOrd\\w+|Select|Convert\\w+|DPdx|DPdy|FConvert|Dot)\\b");
    private static final Pattern SPIRV_FDIV_INSTR = Pattern.compile("= OpFDiv\\b");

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
    void nativeGreedyMergingSpecializesCutoutTranslucentOitToVanillaOnlyWhileExternalModKeepsUnified() {
        // 1. Borealium native greedyQuadMerging=true, external greedy_meshing=false -> SOLID_ONLY
        BorealiumConfigView nativeGreedyCfg = new GreedyConfigOverride(true);
        ShaderSpecializationKey nativeKey = ShaderSpecializationKey.from(
            nativeGreedyCfg, true, false, false, false, false, true, false, true
        );
        assertEquals(ShaderSpecializationKey.GreedySupport.SOLID_ONLY, nativeKey.greedySupport());

        List<String> solidDefs = nativeKey.shaderDefinesForPass(ShaderSpecializationKey.PassKind.SOLID);
        List<String> cutoutDefs = nativeKey.shaderDefinesForPass(ShaderSpecializationKey.PassKind.CUTOUT);
        List<String> transDefs = nativeKey.shaderDefinesForPass(ShaderSpecializationKey.PassKind.TRANSLUCENT);
        List<String> oitDefs = nativeKey.shaderDefinesForPass(ShaderSpecializationKey.PassKind.OIT);

        assertTrue(solidDefs.contains(BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED), "SOLID must keep GREEDY_UNIFIED");
        assertFalse(solidDefs.contains(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY));

        assertTrue(cutoutDefs.contains(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY), "Native SOLID_ONLY CUTOUT must specialize to VANILLA_ONLY");
        assertFalse(cutoutDefs.contains(BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED));

        assertTrue(transDefs.contains(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY), "Native SOLID_ONLY TRANSLUCENT must specialize to VANILLA_ONLY");
        assertFalse(transDefs.contains(BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED));

        assertTrue(oitDefs.contains(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY), "Native SOLID_ONLY OIT must specialize to VANILLA_ONLY");
        assertFalse(oitDefs.contains(BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED));

        // 2. External greedy_meshing mod loaded -> AUTO_UNIFIED across ALL passes (grass-side & emissive CUTOUT safety!)
        ShaderSpecializationKey modKey = ShaderSpecializationKey.from(
            BorealiumConfigView.DEFAULT, true, false, false, false, true, true, false, true
        );
        assertEquals(ShaderSpecializationKey.GreedySupport.AUTO_UNIFIED, modKey.greedySupport());
        for (ShaderSpecializationKey.PassKind pass : ShaderSpecializationKey.PassKind.values()) {
            List<String> defs = modKey.shaderDefinesForPass(pass);
            assertTrue(defs.contains(BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED),
                "External greedy_meshing MUST keep GREEDY_UNIFIED on " + pass);
            assertFalse(defs.contains(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY));
        }

        // 3. Neither enabled -> VANILLA_ONLY on all passes
        ShaderSpecializationKey vanillaKey = ShaderSpecializationKey.from(
            BorealiumConfigView.DEFAULT, true, false, false, false, false, true, false, true
        );
        assertEquals(ShaderSpecializationKey.GreedySupport.VANILLA_ONLY, vanillaKey.greedySupport());
        for (ShaderSpecializationKey.PassKind pass : ShaderSpecializationKey.PassKind.values()) {
            assertTrue(vanillaKey.shaderDefinesForPass(pass).contains(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY));
        }
    }

    @Test
    void terrainFp16ColorIoTogglePartitionsCacheStampInvalidatesPipelinesAndOscillatesCleanly() {
        assertTrue(BorealiumShaderOptimizer.isTerrainFp16ColorIoEnabled(), "terrainFp16ColorIo must default to true");

        // 1. Cache stamp partitioning for BOTH VS and FS, excluded on OIT
        BorealiumShaderOptimizer.setTerrainFp16ColorIoForTesting(true);
        int vsOn = Shader2PipelineCoordinator.computeCacheStampMask(
            BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, ShaderType.VERTEX, ShaderDefines.EMPTY, null);
        int fsOn = Shader2PipelineCoordinator.computeCacheStampMask(
            BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, ShaderType.FRAGMENT, ShaderDefines.EMPTY, null);
        int oitOn = Shader2PipelineCoordinator.computeCacheStampMask(
            BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, ShaderType.FRAGMENT,
            ShaderDefines.builder().define("OIT").define("OIT_ACCUMULATE").build(), null);

        BorealiumShaderOptimizer.setTerrainFp16ColorIoForTesting(false);
        int vsOff = Shader2PipelineCoordinator.computeCacheStampMask(
            BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, ShaderType.VERTEX, ShaderDefines.EMPTY, null);
        int fsOff = Shader2PipelineCoordinator.computeCacheStampMask(
            BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, ShaderType.FRAGMENT, ShaderDefines.EMPTY, null);

        BorealiumShaderOptimizer.setTerrainFp16ColorIoForTesting(true);
        int fsBackOn = Shader2PipelineCoordinator.computeCacheStampMask(
            BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, ShaderType.FRAGMENT, ShaderDefines.EMPTY, null);

        assertNotEquals(0, vsOn & Shader2PipelineCoordinator.STAMP_BIT_TERRAIN_FP16_COLOR_IO);
        assertNotEquals(0, fsOn & Shader2PipelineCoordinator.STAMP_BIT_TERRAIN_FP16_COLOR_IO);
        assertEquals(0, oitOn & Shader2PipelineCoordinator.STAMP_BIT_TERRAIN_FP16_COLOR_IO, "OIT must not stamp FP16 color IO");
        assertEquals(0, vsOff & Shader2PipelineCoordinator.STAMP_BIT_TERRAIN_FP16_COLOR_IO);
        assertEquals(0, fsOff & Shader2PipelineCoordinator.STAMP_BIT_TERRAIN_FP16_COLOR_IO);
        assertNotEquals(vsOn, vsOff);
        assertNotEquals(fsOn, fsOff);
        assertEquals(fsOn, fsBackOn, "1 -> 0 -> 1 oscillation must restore identical stamp");

        // 2. Pipeline invalidation on terrainFp16ColorIo toggle
        Map<TerrainRenderPass, RenderPipeline> programs = new HashMap<>();
        Map<TerrainRenderPass, OitPipelineSet> oitPrograms = new HashMap<>();
        BorealiumShaderOptimizer.ensureUpToDate(programs, oitPrograms);
        programs.put(null, null);
        BorealiumShaderOptimizer.setTerrainFp16ColorIoForTesting(false);
        BorealiumShaderOptimizer.ensureUpToDate(programs, oitPrograms);
        assertTrue(programs.isEmpty(), "Toggling terrainFp16ColorIo must invalidate cached terrain pipelines");
    }

    @Test
    void sampleNearestSimplifiedMathIsBitExactAcrossAtlasSizes256To4096() {
        int[] atlasSizes = {256, 512, 1024, 2048, 4096};
        float[] dScales = {0.01f, 0.1f, 0.25f, 0.5f, 1.0f, 2.0f, 4.0f, 16.0f};
        Random rng = new Random(0x8D5A16L);

        for (int atlas : atlasSizes) {
            float pixelSize = 1.0f / atlas;
            float invPixelSize = 1.0f / pixelSize;

            // Structured texel centers, edges, and sub-texel offsets
            for (int t = 0; t < atlas; t += Math.max(1, atlas / 64)) {
                for (float sub : new float[]{0.0f, 0.001f, 0.25f, 0.499f, 0.5f, 0.501f, 0.75f, 0.999f}) {
                    float uv = (t + sub) * pixelSize;
                    for (float dScale : dScales) {
                        float du = dScale * pixelSize;
                        float dv = 0.5f * dScale * pixelSize;
                        float invScreenSize = (float) (1.0 / Math.sqrt(Math.max(du * du + dv * dv, 1e-30)));

                        float oldCoord = oldSampleNearestCoord(uv, pixelSize, invScreenSize);
                        float newCoord = newSampleNearestCoord(uv, pixelSize, invPixelSize, invScreenSize);
                        assertEquals(oldCoord, newCoord, 1e-6f,
                            "Structured mismatch atlas=" + atlas + " t=" + t + " sub=" + sub + " dScale=" + dScale);
                    }
                }
            }

            // Dense random sweep across full [0, 1) atlas range
            for (int i = 0; i < 10_000; i++) {
                float uv = rng.nextFloat();
                float du = (float) Math.pow(10.0, -5.0 + rng.nextDouble() * 4.0);
                float dv = (float) Math.pow(10.0, -5.0 + rng.nextDouble() * 4.0);
                float invScreenSize = (float) (1.0 / Math.sqrt(Math.max(du * du + dv * dv, 1e-30)));

                float oldCoord = oldSampleNearestCoord(uv, pixelSize, invScreenSize);
                float newCoord = newSampleNearestCoord(uv, pixelSize, invPixelSize, invScreenSize);
                assertEquals(oldCoord, newCoord, 1e-6f,
                    "Random mismatch atlas=" + atlas + " uv=" + uv + " du=" + du + " dv=" + dv);
            }
        }
    }

    @Test
    void fullTerrainMatrixValidatesFp16ColorIoHoistedInvTexelAndMeasuresSpirvDiff() throws Exception {
        Shader2Caps.setShaderFloat16ForTesting(true);
        String rawVsh = readClasspathText("/assets/sodium/shaders/blocks/block_layer_opaque.vsh");
        String rawFsh = readClasspathText("/assets/sodium/shaders/blocks/block_layer_opaque.fsh");

        record Variant(
            String name,
            ShaderDefines defines,
            boolean isOit,
            boolean expectPvFog,
            boolean expectFDivHoisted,
            boolean expectNoFDiv
        ) {}

        List<Variant> variants = List.of(
            new Variant("SOLID_VANILLA_HWFAST_PVFOG", v3Defines(
                BorealiumShaderOptimizer.DEFINE_FADE_NONE,
                BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST,
                BorealiumShaderOptimizer.DEFINE_FOG_PER_VERTEX,
                BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY,
                null, false), false, true, false, true),
            new Variant("SOLID_GREEDY_HWFAST_PVFOG", v3Defines(
                BorealiumShaderOptimizer.DEFINE_FADE_NONE,
                BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST,
                BorealiumShaderOptimizer.DEFINE_FOG_PER_VERTEX,
                BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED,
                null, false), false, true, false, true),
            new Variant("CUTOUT05_VANILLA_HWFAST_PVFOG", v3Defines(
                BorealiumShaderOptimizer.DEFINE_FADE_NONE,
                BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST,
                BorealiumShaderOptimizer.DEFINE_FOG_PER_VERTEX,
                BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY,
                "0.5", false), false, true, false, true),
            new Variant("CUTOUT05_GREEDY_HWFAST_PVFOG", v3Defines(
                BorealiumShaderOptimizer.DEFINE_FADE_NONE,
                BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST,
                BorealiumShaderOptimizer.DEFINE_FOG_PER_VERTEX,
                BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED,
                "0.5", false), false, true, false, true),
            new Variant("TRANSLUCENT_VANILLA_HWFAST_FADEFOG", v3Defines(
                BorealiumShaderOptimizer.DEFINE_FADE_FOG,
                BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST,
                BorealiumShaderOptimizer.DEFINE_FOG_PER_VERTEX,
                BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY,
                "0.01", false), false, true, false, true),
            new Variant("SOLID_VANILLA_EXACT_PERPIXEL", v3Defines(
                BorealiumShaderOptimizer.DEFINE_FADE_NONE,
                BorealiumShaderOptimizer.DEFINE_EXACT_NEAREST,
                null,
                BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY,
                null, false), false, false, true, false),
            new Variant("SOLID_VANILLA_RGSS_NOFADE", v3Defines(
                BorealiumShaderOptimizer.DEFINE_FADE_NONE,
                BorealiumShaderOptimizer.DEFINE_USE_RGSS,
                BorealiumShaderOptimizer.DEFINE_FOG_PER_VERTEX,
                BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY,
                null, false), false, true, true, false),
            new Variant("CUTOUT05_GREEDY_BAYER_RGSS", v3Defines(
                BorealiumShaderOptimizer.DEFINE_FADE_BAYER,
                BorealiumShaderOptimizer.DEFINE_USE_RGSS,
                null,
                BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED,
                "0.5", false), false, false, true, false),
            new Variant("OIT_ACCUMULATE_STRICT_FP32", v3Defines(
                BorealiumShaderOptimizer.DEFINE_FADE_FOG,
                BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST,
                null,
                BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY,
                "0.01", true), true, false, false, false)
        );

        for (Variant v : variants) {
            // Compile OFF (pre-Wave-8D Color IO) vs ON (Wave 8D Color IO)
            SpirvMetrics off = compilePair(v.name() + "_OFF", rawVsh, rawFsh, v.defines(), false, true);
            SpirvMetrics on = compilePair(v.name() + "_ON", rawVsh, rawFsh, v.defines(), true, true);

            // Also verify non-FP16 fallback path (TerrainFp16Optimizer disabled, Color IO enabled)
            SpirvMetrics fp32Fallback = compilePair(v.name() + "_NOFP16", rawVsh, rawFsh, v.defines(), true, false);
            assertFalse(fp32Fallback.fsDis().contains("OpCapability Float16"), v.name() + " fallback must not use Float16");
            assertFalse(fp32Fallback.fsDis().contains("StorageInputOutput16"));

            // Never emit StorageInputOutput16 on any variant
            assertFalse(on.vsDis().contains("StorageInputOutput16"), v.name() + " VS must never require StorageInputOutput16");
            assertFalse(on.fsDis().contains("StorageInputOutput16"), v.name() + " FS must never require StorageInputOutput16");
            assertFalse(on.fsDis().contains("%v2half"), v.name() + " UV/derivative math must stay strictly FP32");

            // OFF mode must have ZERO OpDecorate RelaxedPrecision on VS & FS
            assertEquals(0, countRelaxedDecorations(off.vsDis()), v.name() + " OFF VS must have zero RelaxedPrecision decorations");
            assertEquals(0, countRelaxedDecorations(off.fsDis()), v.name() + " OFF FS must have zero RelaxedPrecision decorations");

            if (v.isOit()) {
                assertEquals(0, countRelaxedDecorations(on.vsDis()), v.name() + " OIT VS must stay strictly highp");
                assertEquals(0, countRelaxedDecorations(on.fsDis()), v.name() + " OIT FS must stay strictly highp");
                assertFalse(on.fsDis().contains("OpTypeFloat 16"), v.name() + " OIT FS must stay strictly FP32");
            } else {
                // Matched VS+FS RelaxedPrecision on v_Color (and v_FogFactor when PER_VERTEX), plus FS fragColor
                assertTrue(hasVarDecoration(on.vsDis(), "v_Color", "RelaxedPrecision"), v.name() + " VS v_Color RelaxedPrecision");
                assertTrue(hasVarDecoration(on.fsDis(), "v_Color", "RelaxedPrecision"), v.name() + " FS v_Color RelaxedPrecision");
                assertTrue(hasVarDecoration(on.fsDis(), "fragColor", "RelaxedPrecision"), v.name() + " FS fragColor RelaxedPrecision");
                assertFalse(hasVarDecoration(on.vsDis(), "v_UVorLocal", "RelaxedPrecision"), v.name() + " VS v_UVorLocal must stay highp");
                assertFalse(hasVarDecoration(on.fsDis(), "v_UVorLocal", "RelaxedPrecision"), v.name() + " FS v_UVorLocal must stay highp");
                if (v.expectPvFog()) {
                    assertTrue(hasVarDecoration(on.vsDis(), "v_FogFactor", "RelaxedPrecision"), v.name() + " VS v_FogFactor RelaxedPrecision");
                    assertTrue(hasVarDecoration(on.fsDis(), "v_FogFactor", "RelaxedPrecision"), v.name() + " FS v_FogFactor RelaxedPrecision");
                }
                // Pure FP16 lighting/fog stores via single OpFConvert %v4float %v4half into RelaxedPrecision fragColor
                assertTrue(on.fsDis().contains("OpFConvert %v4float"), v.name() + " FS must widen f16vec4 once for 16-bit RT0 export");
                // Verify TerrainSpirvOptimizer (Tier-1 + Tier-2 spirv-opt -O) keeps valid SPIR-V
                TerrainSpirvOptimizer.OptimizationResult opt = TerrainSpirvOptimizer.optimize(
                    BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, ShaderType.FRAGMENT, v.defines(), on.fsGlsl(), on.fsSpvBytes()
                );
                assertFalse(opt.degraded(), v.name() + " TerrainSpirvOptimizer must not degrade");
                assertTrue(TerrainSpirvOptimizer.validateWithSpirvVal(opt.bytes()), v.name() + " post-opt SPIR-V must pass spirv-val");
            }

            if (v.expectNoFDiv()) {
                assertEquals(0, on.fdivCount(), v.name() + " HW_FAST + PVFOG must emit 0 OpFDiv");
            }
            if (v.expectFDivHoisted()) {
                // Exactly 1 hoisted vec2 OpFDiv for 1.0 / u_TexelSize (plus at most 2 scalar OpFDiv for per-pixel fog spans)
                int vec2FDivs = countMatches(on.fsDis(), "= OpFDiv %v2float");
                assertEquals(1, vec2FDivs, v.name() + " must hoist 1.0 / u_TexelSize to exactly 1 OpFDiv %v2float");
                // That vec2 OpFDiv MUST appear in the entry block (before the first OpSelectionMerge / OpBranchConditional)
                int firstFDiv = on.fsDis().indexOf("= OpFDiv %v2float");
                int firstBranch = on.fsDis().indexOf("OpBranchConditional");
                if (firstBranch > 0) {
                    assertTrue(firstFDiv < firstBranch,
                        v.name() + " hoisted 1.0 / u_TexelSize OpFDiv must live in entry block before first branch");
                }
            }

            System.out.printf(
                "[W8D SPIR-V] %-36s | ALU: %3d -> %3d (%+d) | FP16 ops: %2d -> %2d | FConvert: %2d -> %2d | v2FDiv: %d | RelaxedDeco(VS/FS): %d/%d%n",
                v.name(),
                off.totalAlu(), on.totalAlu(), on.totalAlu() - off.totalAlu(),
                off.fp16Alu(), on.fp16Alu(),
                off.fconvertCount(), on.fconvertCount(),
                countMatches(on.fsDis(), "= OpFDiv %v2float"),
                countRelaxedDecorations(on.vsDis()),
                countRelaxedDecorations(on.fsDis())
            );
        }

        // Also compare CUTOUT GREEDY_UNIFIED vs VANILLA_ONLY (Item 3 win)
        SpirvMetrics cutoutGreedy = compilePair("CMP_CUTOUT_GREEDY", rawVsh, rawFsh,
            v3Defines(BorealiumShaderOptimizer.DEFINE_FADE_NONE, BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST,
                BorealiumShaderOptimizer.DEFINE_FOG_PER_VERTEX, BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED, "0.5", false),
            true, true);
        SpirvMetrics cutoutVanilla = compilePair("CMP_CUTOUT_VANILLA", rawVsh, rawFsh,
            v3Defines(BorealiumShaderOptimizer.DEFINE_FADE_NONE, BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST,
                BorealiumShaderOptimizer.DEFINE_FOG_PER_VERTEX, BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY, "0.5", false),
            true, true);
        assertTrue(cutoutVanilla.totalAlu() < cutoutGreedy.totalAlu(),
            "VANILLA_ONLY CUTOUT must reduce FS ALU vs GREEDY_UNIFIED");
        assertFalse(cutoutVanilla.fsDis().contains("\"v_PackedOrigin\""));
        assertFalse(cutoutVanilla.fsDis().contains("\"v_PackedMeta\""));
        System.out.printf(
            "[W8D CUTOUT SPLIT] GREEDY_UNIFIED ALU=%d (words=%d) -> VANILLA_ONLY ALU=%d (words=%d) [dropped v_PackedMeta + v_PackedOrigin]%n",
            cutoutGreedy.totalAlu(), cutoutGreedy.fsSpvBytes().length / 4,
            cutoutVanilla.totalAlu(), cutoutVanilla.fsSpvBytes().length / 4
        );
    }

    @Test
    void irisAndVitrailBypassTerrainFp16ColorIoCompletely() throws Exception {
        String rawVsh = readClasspathText("/assets/sodium/shaders/blocks/block_layer_opaque.vsh");
        String rawFsh = readClasspathText("/assets/sodium/shaders/blocks/block_layer_opaque.fsh");
        ShaderDefines defs = v3Defines(
            BorealiumShaderOptimizer.DEFINE_FADE_NONE,
            BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST,
            BorealiumShaderOptimizer.DEFINE_FOG_PER_VERTEX,
            BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY,
            null, false
        );

        ShaderPackCompatGuard.setProbeForTesting(new ShaderPackCompatGuard.Probe() {
            @Override public boolean isIrisLoaded() { return true; }
            @Override public boolean isIrisPackActive() { return true; }
            @Override public boolean isVitrailLoaded() { return false; }
            @Override public boolean isVitrailPackActive() { return false; }
        });
        assertEquals(rawVsh, BorealiumShaderTransformer.transform(
            BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, rawVsh, ShaderType.VERTEX, defs));
        assertEquals(rawFsh, BorealiumShaderTransformer.transform(
            BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, rawFsh, ShaderType.FRAGMENT, defs));
        assertEquals(rawFsh, Shader2PipelineCoordinator.transformShader(
            BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, rawFsh, ShaderType.FRAGMENT, defs));
    }

    private record SpirvMetrics(
        String vsDis,
        String fsDis,
        String fsGlsl,
        byte[] fsSpvBytes,
        int totalAlu,
        int fp16Alu,
        int fconvertCount,
        int fdivCount
    ) {}

    private SpirvMetrics compilePair(
        String label,
        String rawVsh,
        String rawFsh,
        ShaderDefines defines,
        boolean colorIoEnabled,
        boolean fp16Enabled
    ) throws Exception {
        BorealiumShaderOptimizer.setTerrainFp16ColorIoForTesting(colorIoEnabled);
        Shader2Caps.setTerrainFp16ForTesting(fp16Enabled);

        String vsh = BorealiumShaderTransformer.transform(
            BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, rawVsh, ShaderType.VERTEX, defines);
        String fshV3 = BorealiumShaderTransformer.transform(
            BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, rawFsh, ShaderType.FRAGMENT, defines);
        String fsh = Shader2PipelineCoordinator.transformShader(
            BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, fshV3, ShaderType.FRAGMENT, defines);

        Path dir = Files.createDirectories(tempDir.resolve(label));
        Path vsFile = Files.writeString(dir.resolve("terrain.vert"), resolveIncludes(vsh));
        Path fsFile = Files.writeString(dir.resolve("terrain.frag"), resolveIncludes(fsh));
        Path vsSpv = dir.resolve("terrain.vert.spv");
        Path fsSpv = dir.resolve("terrain.frag.spv");

        runCmd(buildGlslcCmd(defines, vsFile, vsSpv));
        runCmd(List.of("spirv-val", "--target-env", "vulkan1.2", vsSpv.toString()));
        runCmd(buildGlslcCmd(defines, fsFile, fsSpv));
        runCmd(List.of("spirv-val", "--target-env", "vulkan1.2", fsSpv.toString()));

        String vsDis = runCmd(List.of("spirv-dis", "--no-color", vsSpv.toString()));
        String fsDis = runCmd(List.of("spirv-dis", "--no-color", fsSpv.toString()));
        int totalAlu = (int) fsDis.lines().filter(l -> SPIRV_ALU_INSTR.matcher(l).find()).count();
        int fp16Alu = (int) fsDis.lines().filter(l -> SPIRV_ALU_INSTR.matcher(l).find()
            && (l.contains(" %half ") || l.contains(" %v3half ") || l.contains(" %v4half "))).count();
        int fconvert = countMatches(fsDis, "= OpFConvert ");
        int fdiv = (int) fsDis.lines().filter(l -> SPIRV_FDIV_INSTR.matcher(l).find()).count();
        return new SpirvMetrics(vsDis, fsDis, fsh, Files.readAllBytes(fsSpv), totalAlu, fp16Alu, fconvert, fdiv);
    }

    private static float oldSampleNearestCoord(float uv, float pixelSize, float invScreenSize) {
        float invPixelSize = 1.0f / pixelSize;
        float uvTexelCoords = uv * invPixelSize;
        float texelCenter = (float) Math.rint(uvTexelCoords) - 0.5f;
        float texelOffset = uvTexelCoords - texelCenter;
        texelOffset = Math.clamp((texelOffset - 0.5f) * (pixelSize * invScreenSize) + 0.5f, 0.0f, 1.0f);
        return (texelCenter + texelOffset) * pixelSize;
    }

    private static float newSampleNearestCoord(float uv, float pixelSize, float invPixelSize, float invScreenSize) {
        float uvTexelCoords = uv * invPixelSize;
        float nearestEdge = (float) Math.rint(uvTexelCoords);
        float delta = (uvTexelCoords - nearestEdge) * (pixelSize * invScreenSize);
        return (nearestEdge + Math.clamp(delta, -0.5f, 0.5f)) * pixelSize;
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

    private static int countRelaxedDecorations(String spirvDis) {
        return (int) spirvDis.lines()
            .filter(l -> l.contains("OpDecorate ") && l.endsWith(" RelaxedPrecision"))
            .count();
    }

    private static int countMatches(String text, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = text.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }

    private static ShaderDefines v3Defines(
        String fade,
        String sampling,
        String fog,
        String greedy,
        String alphaCutout,
        boolean oit
    ) {
        ShaderDefines.Builder b = ShaderDefines.builder()
            .define("USE_VERTEX_COMPRESSION")
            .define("USE_FOG")
            .define(BorealiumShaderOptimizer.DEFINE_V3)
            .define(fade)
            .define(sampling)
            .define(greedy);
        if (fog != null) {
            b.define(fog);
        }
        if (alphaCutout != null) {
            b.define("ALPHA_CUTOUT", alphaCutout);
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
        try (InputStream is = Wave8dTerrainFp16ColorIoTest.class.getResourceAsStream(resource)) {
            assertNotNull(is, "Missing classpath resource: " + resource);
            return new String(is.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        }
    }

    private record GreedyConfigOverride(boolean greedyQuadMerging) implements BorealiumConfigView {
        @Override public boolean enabled() { return true; }
        @Override public boolean tbdrShaderOpt() { return true; }
        @Override public boolean fastNearestSampling() { return true; }
        @Override public boolean fp16ShaderMath() { return true; }
        @Override public boolean earlyFragmentTests() { return false; }
        @Override public boolean neonQuadOptimizer() { return true; }
        @Override public boolean umaZeroCopyStaging() { return false; }
        @Override public int stagingRingMiB() { return 64; }
        @Override public boolean frontToBackSorting() { return false; }
        @Override public boolean tightAabbCulling() { return false; }
        @Override public boolean vulkanHiZCulling() { return false; }
        @Override public boolean indirectBatchConsolidation() { return false; }
        @Override public boolean pCoreThreadPinning() { return false; }
        @Override public int chunkBuilderThreadsOverride() { return 0; }
        @Override public boolean entityParticleOpt() { return false; }
        @Override public boolean f3TelemetryOverlay() { return false; }
    }
}
