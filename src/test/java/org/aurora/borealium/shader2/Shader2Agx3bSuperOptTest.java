package org.aurora.borealium.shader2;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderSource;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.resources.Identifier;
import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.compat.ModCompatMatrix;
import org.aurora.borealium.shader.BorealiumShaderOptimizer;
import org.aurora.borealium.shader.BorealiumShaderTransformer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive AGX3B Shader2 + FP16 ({@code AGX3_TEX_W16}) + Early-Z/HSR + shared include +
 * SPIR-V optimizer validation and numerical parity test suite.
 */
final class Shader2Agx3bSuperOptTest {
    private static final Path MC_JAR = Path.of("/tmp/borealium-ref/pack/mc-26.3.jar");
    private static final Pattern NAMESPACED_INCLUDE =
        Pattern.compile("^\\s*#include\\s+<([a-z0-9_.-]+):([^>]+)>\\s*$", Pattern.MULTILINE);

    private static Map<String, String> vanillaShaders;
    private static Map<String, String> vanillaIncludes;

    @TempDir
    Path tempDir;

    @BeforeAll
    static void loadVanillaShaders() throws IOException {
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
                    vanillaIncludes.put(
                        "minecraft:" + name.substring("assets/minecraft/shaders/include/".length()),
                        text
                    );
                } else {
                    vanillaShaders.put(name.substring("assets/minecraft/shaders/".length()), text);
                }
            }
        }
    }

    @BeforeEach
    void setUp() {
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
        BorealiumMetrics.INSTANCE.setIrisShaderPackActive(false);
        ModCompatMatrix.setInstanceForTesting(null);
        Shader2Caps.resetForTesting();
        ShaderPackCompatGuard.resetForTesting();
        TerrainSpirvOptimizer.resetForTesting();
        SpirvDiskCache.resetDefaultForTesting();
    }

    @AfterEach
    void tearDown() {
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
        BorealiumMetrics.INSTANCE.setIrisShaderPackActive(false);
        ModCompatMatrix.setInstanceForTesting(null);
        Shader2Caps.resetForTesting();
        ShaderPackCompatGuard.resetForTesting();
        TerrainSpirvOptimizer.resetForTesting();
        SpirvDiskCache.resetDefaultForTesting();
    }

    // =========================================================================
    // 1. Driver-version + opt-level cache key invalidation & toggle oscillation
    // =========================================================================

    @Test
    void spirvDiskCacheKeyPartitionsOnDriverVersionOptLevelAndToggleOscillation() {
        String src = "#version 450\nvoid main() {}\n";
        String keyDriverA = SpirvDiskCache.computeKey(
            Shader2Caps.MC_VERSION, Shader2Caps.BOREALIUM_SHADER_REV,
            "1.4.370 Borealis Mesa 27.0.0-devel (git-7a9c176fb6), Borealis",
            "minecraft:core/entity", ShaderType.FRAGMENT,
            true, true, false, 2, true, false,
            TerrainSpirvOptimizer.MODE_RELAXED_FS, "", ShaderDefines.EMPTY, src, "inc-a"
        );
        String keyDriverB = SpirvDiskCache.computeKey(
            Shader2Caps.MC_VERSION, Shader2Caps.BOREALIUM_SHADER_REV,
            "1.4.371 Borealis Mesa 27.1.0-devel (git-deadbeef00), Borealis",
            "minecraft:core/entity", ShaderType.FRAGMENT,
            true, true, false, 2, true, false,
            TerrainSpirvOptimizer.MODE_RELAXED_FS, "", ShaderDefines.EMPTY, src, "inc-a"
        );
        String keyOpt0 = SpirvDiskCache.computeKey(
            Shader2Caps.MC_VERSION, Shader2Caps.BOREALIUM_SHADER_REV,
            "1.4.370 Borealis Mesa 27.0.0-devel (git-7a9c176fb6), Borealis",
            "minecraft:core/entity", ShaderType.FRAGMENT,
            true, true, false, 0, true, false,
            TerrainSpirvOptimizer.MODE_RELAXED_FS, "", ShaderDefines.EMPTY, src, "inc-a"
        );
        assertNotEquals(keyDriverA, keyDriverB, "GPU driver version change MUST invalidate SPIR-V cache key");
        assertNotEquals(keyDriverA, keyOpt0, "shaderc opt level change MUST invalidate SPIR-V cache key");

        // Detected driver info automatically flows into 15-arg overload
        Shader2Caps.setDetectedDriverInfoForTesting("driver-v1");
        String autoV1 = SpirvDiskCache.computeKey(
            Shader2Caps.MC_VERSION, Shader2Caps.BOREALIUM_SHADER_REV,
            "minecraft:core/entity", ShaderType.FRAGMENT,
            true, true, false, 2, true, false,
            TerrainSpirvOptimizer.MODE_OFF, "", ShaderDefines.EMPTY, src, ""
        );
        Shader2Caps.setDetectedDriverInfoForTesting("driver-v2");
        String autoV2 = SpirvDiskCache.computeKey(
            Shader2Caps.MC_VERSION, Shader2Caps.BOREALIUM_SHADER_REV,
            "minecraft:core/entity", ShaderType.FRAGMENT,
            true, true, false, 2, true, false,
            TerrainSpirvOptimizer.MODE_OFF, "", ShaderDefines.EMPTY, src, ""
        );
        assertNotEquals(autoV1, autoV2, "Auto-propagated detectedDriverInfo must partition cache keys");

        // Contrasting workload: rapid 0 -> 1 -> 0 toggle oscillation stays deterministic & idempotent
        Shader2Caps.setShaderFloat16ForTesting(true);
        ShaderDefines dA = Shader2PipelineCoordinator.stampCacheDefines(
            TerrainFp16Optimizer.SHADER_SODIUM_TERRAIN, ShaderType.FRAGMENT, ShaderDefines.EMPTY, null
        );
        Shader2Caps.setTerrainFp16ForTesting(false);
        ShaderDefines dB = Shader2PipelineCoordinator.stampCacheDefines(
            TerrainFp16Optimizer.SHADER_SODIUM_TERRAIN, ShaderType.FRAGMENT, ShaderDefines.EMPTY, null
        );
        Shader2Caps.setTerrainFp16ForTesting(true);
        ShaderDefines dC = Shader2PipelineCoordinator.stampCacheDefines(
            TerrainFp16Optimizer.SHADER_SODIUM_TERRAIN, ShaderType.FRAGMENT, ShaderDefines.EMPTY, null
        );
        assertNotEquals(dA, dB, "Toggling terrainFp16 must change downstream cache stamp");
        assertEquals(dA, dC, "0 -> 1 -> 0 toggle oscillation must restore identical deterministic stamp");
    }

    // =========================================================================
    // 2. Shared #include Optimizer (fog.glsl, sodium:fog.glsl, texture_sampling.glsl)
    // =========================================================================

    @Test
    void sharedIncludeOptimizerTransformsExactVanillaAndRejectsModified() throws Exception {
        String rawMcFog = vanillaIncludes.get(SharedIncludeOptimizer.INCLUDE_MC_FOG);
        String rawTexSamp = vanillaIncludes.get(SharedIncludeOptimizer.INCLUDE_MC_TEXTURE_SAMPLING);
        String rawSodiumFog = readClasspathText("/assets/sodium/shaders/include/fog.glsl");

        assertNotNull(rawMcFog);
        assertNotNull(rawTexSamp);
        assertNotNull(rawSodiumFog);

        String optMcFog = Shader2PipelineCoordinator.transformIncludeSource(SharedIncludeOptimizer.INCLUDE_MC_FOG, rawMcFog);
        String optTexSamp = Shader2PipelineCoordinator.transformIncludeSource(SharedIncludeOptimizer.INCLUDE_MC_TEXTURE_SAMPLING, rawTexSamp);
        String optSodiumFog = Shader2PipelineCoordinator.transformIncludeSource(SharedIncludeOptimizer.INCLUDE_SODIUM_FOG, rawSodiumFog);
        String optSodiumFogAlt = Shader2PipelineCoordinator.transformIncludeSource(SharedIncludeOptimizer.INCLUDE_SODIUM_FOG_ALT, rawSodiumFog);

        assertNotEquals(rawMcFog, optMcFog);
        assertNotEquals(rawTexSamp, optTexSamp);
        assertNotEquals(rawSodiumFog, optSodiumFog);
        assertEquals(optSodiumFog, optSodiumFogAlt);

        // Strictly FP32 / GLSL 330 compatible (no float16_t in shared includes!)
        assertFalse(optMcFog.contains("float16_t"));
        assertFalse(optTexSamp.contains("float16_t"));
        assertFalse(optSodiumFog.contains("float16_t"));
        assertTrue(optMcFog.contains("span > 1e-30"));
        assertTrue(optSodiumFog.contains("span > 1e-30"));
        assertTrue(optTexSamp.contains("inversesqrt("));
        assertTrue(optTexSamp.contains("maxTexelSize2 <= minPixelSize2"));
        assertTrue(optTexSamp.contains("maxTexelSize2 >= 4.0 * minPixelSize2"));

        // Modified custom pack includes MUST be bypassed untouched
        assertEquals(rawMcFog + "\n// mod\n", Shader2PipelineCoordinator.transformIncludeSource(
            SharedIncludeOptimizer.INCLUDE_MC_FOG, rawMcFog + "\n// mod\n"
        ));
        assertEquals(rawSodiumFog + "\n// mod\n", Shader2PipelineCoordinator.transformIncludeSource(
            SharedIncludeOptimizer.INCLUDE_SODIUM_FOG, rawSodiumFog + "\n// mod\n"
        ));
        assertEquals(rawTexSamp + "\n// mod\n", Shader2PipelineCoordinator.transformIncludeSource(
            SharedIncludeOptimizer.INCLUDE_MC_TEXTURE_SAMPLING, rawTexSamp + "\n// mod\n"
        ));

        // Kill switch disables shared include optimization cleanly
        Shader2Caps.setSharedIncludeOptForTesting(false);
        assertEquals(rawMcFog, Shader2PipelineCoordinator.transformIncludeSource(SharedIncludeOptimizer.INCLUDE_MC_FOG, rawMcFog));
        assertEquals(rawTexSamp, Shader2PipelineCoordinator.transformIncludeSource(SharedIncludeOptimizer.INCLUDE_MC_TEXTURE_SAMPLING, rawTexSamp));
        assertEquals(rawSodiumFog, Shader2PipelineCoordinator.transformIncludeSource(SharedIncludeOptimizer.INCLUDE_SODIUM_FOG, rawSodiumFog));
        Shader2Caps.setSharedIncludeOptForTesting(true);
    }

    // =========================================================================
    // 3. Exhaustive Numerical Parity: Fog, RGSS Mip Identity, RGBA8 FP16 Cutout
    // =========================================================================

    private static float vanillaLinearFog(float d, float fogStart, float fogEnd) {
        if (d <= fogStart) {
            return 0.0f;
        } else if (d >= fogEnd) {
            return 1.0f;
        }
        return (d - fogStart) / (fogEnd - fogStart);
    }

    private static float branchlessLinearFog(float d, float fogStart, float fogEnd) {
        float span = fogEnd - fogStart;
        boolean validSpan = span > 1e-30f;
        float invSpan = validSpan ? (1.0f / span) : 0.0f;
        float t = Math.max(0.0f, Math.min(1.0f, (d - fogStart) * invSpan));
        return validSpan ? t : ((d <= fogStart) ? 0.0f : 1.0f);
    }

    @Test
    void branchlessLinearFogParityAndZeroNanAcrossAllCornerCases() {
        float[][] intervals = {
            {0.0f, 128.0f},
            {16.0f, 256.0f},
            {0.0f, 0.0f},              // degenerate equal
            {50.0f, 50.0f},            // degenerate equal non-zero
            {100.0f, 50.0f},           // inverted fogStart > fogEnd
            {1.0f, 1.0f + 1e-35f},     // subnormal/tiny span
            {-10.0f, 10.0f},
            {0.0f, 1e6f}
        };
        float[] distances = {-100.0f, -1.0f, 0.0f, 1e-10f, 1.0f, 16.0f, 49.999f, 50.0f, 50.001f, 75.0f, 100.0f, 128.0f, 256.0f, 1e7f, Float.POSITIVE_INFINITY};

        for (float[] iv : intervals) {
            float start = iv[0];
            float end = iv[1];
            for (float d : distances) {
                float expected = vanillaLinearFog(d, start, end);
                float actual = branchlessLinearFog(d, start, end);
                assertFalse(Float.isNaN(actual), "Branchless fog must NEVER emit NaN for d=" + d + ", [" + start + "," + end + "]");
                assertTrue(actual >= 0.0f && actual <= 1.0f, "Fog must stay within [0,1]");
                assertEquals(expected, actual, 1e-6f, "Fog mismatch for d=" + d + ", [" + start + "," + end + "]");
            }
        }
    }

    @Test
    void rgssAlgebraicMipLevelMatchesVanillaSqrtFormulaAcrossAspectRatios() {
        float minPixelSize = 1.0f / 2048.0f;
        float minPixelSize2 = minPixelSize * minPixelSize;
        float[] scales = {1.01f, 1.5f, 2.0f, 4.0f, 8.0f, 16.0f, 64.0f};
        float[] aspects = {0.0f, 0.1f, 0.25f, 0.5f, 1.0f, 2.0f, 4.0f, 16.0f};

        for (float sx : scales) {
            for (float aspect : aspects) {
                float tsx = sx * minPixelSize;
                float tsy = (aspect == 0.0f) ? 0.0f : (sx * aspect * minPixelSize);
                // Vanilla: log2(max(sqrt(min(tsx,tsy) * max(tsx,tsy)), minPixelSize) / minPixelSize)
                // Notice min(tsx,tsy) * max(tsx,tsy) == tsx * tsy identically!
                float minTs = Math.min(tsx, tsy);
                float maxTs = Math.max(tsx, tsy);
                float texelArea = Math.max((float) Math.sqrt(minTs * maxTs), minPixelSize);
                float vanillaMip = (float) (Math.log(texelArea / minPixelSize) / Math.log(2.0));

                float ts2x = tsx * tsx;
                float ts2y = tsy * tsy;
                float mipArea2 = Math.max(ts2x * ts2y, minPixelSize2 * minPixelSize2);
                float optMip = Math.max(0.0f, (float) (0.25 * (Math.log(mipArea2) / Math.log(2.0)) - (Math.log(minPixelSize) / Math.log(2.0))));

                assertFalse(Float.isNaN(optMip), "optMip must never be NaN");
                assertEquals(vanillaMip, optMip, 1e-4f, "Mip mismatch for sx=" + sx + ", aspect=" + aspect);
            }
        }
    }

    @Test
    void rgba8UnormCutoutAlphaComparisonIsBitExactInFloat16() {
        float[] thresholds = {0.0f, 0.1f, 0.5f};
        for (float thr : thresholds) {
            float thr16 = Float.float16ToFloat(Float.floatToFloat16(thr));
            for (int k = 0; k <= 255; k++) {
                float alpha32 = k / 255.0f;
                float alpha16 = Float.float16ToFloat(Float.floatToFloat16(alpha32));
                boolean discard32 = alpha32 < thr;
                boolean discard16 = alpha16 < thr16;
                assertEquals(
                    discard32, discard16,
                    "FP16 cutout decision diverged at k=" + k + "/255, threshold=" + thr
                );
            }
        }
    }

    // =========================================================================
    // 4. Sodium Terrain AGX3_TEX_W16 + RGSS FP16 Compilation & SPIR-V Inspection
    // =========================================================================

    @Test
    void sodiumTerrainFp16CompilesAcrossAllV3AndStockVariantsWithOitStrictlyFp32() throws Exception {
        assertTerrainFp16Matrix(
            readClasspathText("/assets/sodium/shaders/blocks/block_layer_opaque.fsh"), "");
    }

    /**
     * Polydium 1.5.3 rewrites Sodium's terrain fragment source before Borealium sees it. Every V3
     * and stock variant must still reach the FP16 path, and OIT must still stay FP32.
     */
    @Test
    void sodiumTerrainFp16SurvivesPolydiumRgssEarlyOutPatchAcrossAllVariants() throws Exception {
        String rawFsh = readClasspathText("/assets/sodium/shaders/blocks/block_layer_opaque.fsh");
        String patched = applyPolydium153RgssPatch(rawFsh);
        assertNotEquals(rawFsh, patched, "Polydium 1.5.3 RGSS patch must apply to the reference Sodium shader");
        assertTerrainFp16Matrix(patched, "POLYDIUM_");
    }

    @Test
    void stockTerrainRecognitionAcceptsOnlyTheExactPolydiumRgssPatch() throws Exception {
        String rawFsh = readClasspathText("/assets/sodium/shaders/blocks/block_layer_opaque.fsh");
        String patched = applyPolydium153RgssPatch(rawFsh);
        assertTrue(TerrainSpirvOptimizer.isStockSodiumTerrainFsh(rawFsh));
        assertTrue(TerrainSpirvOptimizer.isStockSodiumTerrainFsh(patched));
        assertTrue(TerrainSpirvOptimizer.isStockSodiumTerrainFsh(patched.replace("\n", "\r\n")));

        // Any other edit on top of the patch is still an unknown shader.
        assertFalse(TerrainSpirvOptimizer.isStockSodiumTerrainFsh(
            patched.replace("rgssColor *= 0.25;", "rgssColor *= 0.5;")));
        assertFalse(TerrainSpirvOptimizer.isStockSodiumTerrainFsh(
            patched.replace("blendFactor == 1.0", "blendFactor >= 0.5")));
        assertFalse(TerrainSpirvOptimizer.isStockSodiumTerrainFsh(
            patched.replace("blendFactor == 0.0", "blendFactor <= 0.5")));
        // A duplicated early-out is not what Polydium emits.
        assertFalse(TerrainSpirvOptimizer.isStockSodiumTerrainFsh(
            patched.replace(POLYDIUM_RGSS_ONLY, POLYDIUM_RGSS_ONLY + POLYDIUM_RGSS_ONLY)));
    }

    private static final String POLYDIUM_BLEND =
        "    float blendFactor = smoothstep(transitionStart, transitionEnd, maxTexelSize);\n";
    private static final String POLYDIUM_NEAREST_ONLY =
        "    if (blendFactor == 0.0) {\n"
            + "        return sampleNearest(source, uv, pixelSize, du, dv, texelScreenSize);\n    }\n";
    private static final String POLYDIUM_MIX =
        "    vec4 nearestColor = sampleNearest(source, uv, pixelSize, du, dv, texelScreenSize);\n\n"
            + "    return mix(nearestColor, rgssColor, blendFactor);\n";
    private static final String POLYDIUM_RGSS_ONLY =
        "    if (blendFactor == 1.0) {\n        return rgssColor;\n    }\n";

    /** Same string edits as {@code TerrainRgss.patch} in {@code polydium-1.5.3+26.3.jar}. */
    private static String applyPolydium153RgssPatch(String source) {
        return source.replace("\r\n", "\n")
            .replace(POLYDIUM_BLEND, POLYDIUM_BLEND + POLYDIUM_NEAREST_ONLY)
            .replace(POLYDIUM_MIX, POLYDIUM_RGSS_ONLY + POLYDIUM_MIX);
    }

    private void assertTerrainFp16Matrix(String rawFsh, String labelPrefix) throws Exception {
        Shader2Caps.setShaderFloat16ForTesting(true);
        String rawVsh = readClasspathText("/assets/sodium/shaders/blocks/block_layer_opaque.vsh");

        record Variant(String name, boolean useV3, ShaderDefines defines, boolean expectFp16, boolean expectDiscard) {}
        List<Variant> variants = List.of(
            new Variant("V3_SOLID_HW_FAST_NO_FADE", true, ShaderDefines.builder()
                .define("USE_FOG")
                .define(BorealiumShaderOptimizer.DEFINE_V3)
                .define(BorealiumShaderOptimizer.DEFINE_FADE_NONE)
                .define(BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST)
                .define(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY)
                .build(), true, false),
            new Variant("V3_CUTOUT_01_EXACT_NEAREST", true, ShaderDefines.builder()
                .define("USE_FOG")
                .define("ALPHA_CUTOUT", 0.1f)
                .define(BorealiumShaderOptimizer.DEFINE_V3)
                .define(BorealiumShaderOptimizer.DEFINE_FADE_NONE)
                .define(BorealiumShaderOptimizer.DEFINE_EXACT_NEAREST)
                .define(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY)
                .build(), true, true),
            new Variant("V3_SOLID_RGSS_FADE_FOG", true, ShaderDefines.builder()
                .define("USE_FOG")
                .define(BorealiumShaderOptimizer.DEFINE_V3)
                .define(BorealiumShaderOptimizer.DEFINE_FADE_FOG)
                .define(BorealiumShaderOptimizer.DEFINE_USE_RGSS)
                .define(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY)
                .build(), true, false),
            new Variant("V3_GREEDY_CUTOUT_BAYER_RGSS", true, ShaderDefines.builder()
                .define("USE_FOG")
                .define("ALPHA_CUTOUT", 0.5f)
                .define(BorealiumShaderOptimizer.DEFINE_V3)
                .define(BorealiumShaderOptimizer.DEFINE_FADE_BAYER)
                .define(BorealiumShaderOptimizer.DEFINE_USE_RGSS)
                .define(BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED)
                .build(), true, true),
            new Variant("V3_GREEDY_SOLID_HW_FAST_NO_FADE_PVFOG", true, ShaderDefines.builder()
                .define("USE_FOG")
                .define(BorealiumShaderOptimizer.DEFINE_V3)
                .define(BorealiumShaderOptimizer.DEFINE_FADE_NONE)
                .define(BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST)
                .define(BorealiumShaderOptimizer.DEFINE_FOG_PER_VERTEX)
                .define(BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED)
                .build(), true, false),
            new Variant("V3_GREEDY_CUTOUT_HW_FAST_NO_FADE_PVFOG", true, ShaderDefines.builder()
                .define("USE_FOG")
                .define("ALPHA_CUTOUT", 0.5f)
                .define(BorealiumShaderOptimizer.DEFINE_V3)
                .define(BorealiumShaderOptimizer.DEFINE_FADE_NONE)
                .define(BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST)
                .define(BorealiumShaderOptimizer.DEFINE_FOG_PER_VERTEX)
                .define(BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED)
                .build(), true, true),
            new Variant("V3_GREEDY_SOLID_EXACT_NEAREST_NO_FADE", true, ShaderDefines.builder()
                .define("USE_FOG")
                .define(BorealiumShaderOptimizer.DEFINE_V3)
                .define(BorealiumShaderOptimizer.DEFINE_FADE_NONE)
                .define(BorealiumShaderOptimizer.DEFINE_EXACT_NEAREST)
                .define(BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED)
                .build(), true, false),
            new Variant("V3_GREEDY_SOLID_HW_FAST_FADE_FOG", true, ShaderDefines.builder()
                .define("USE_FOG")
                .define(BorealiumShaderOptimizer.DEFINE_V3)
                .define(BorealiumShaderOptimizer.DEFINE_FADE_FOG)
                .define(BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST)
                .define(BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED)
                .build(), true, false),
            new Variant("V3_OIT_ACCUMULATE_STRICT_FP32", true, ShaderDefines.builder()
                .define("USE_FOG")
                .define("OIT")
                .define("OIT_ACCUMULATE")
                .define(BorealiumShaderOptimizer.DEFINE_V3)
                .define(BorealiumShaderOptimizer.DEFINE_FADE_NONE)
                .define(BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST)
                .define(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY)
                .build(), false, false),
            new Variant("STOCK_SODIUM_SOLID_FP16", false, ShaderDefines.builder()
                .define("USE_FOG")
                .build(), true, false),
            new Variant("STOCK_SODIUM_CUTOUT_05_FP16", false, ShaderDefines.builder()
                .define("USE_FOG")
                .define("ALPHA_CUTOUT", 0.5f)
                .build(), true, true),
            new Variant("STOCK_SODIUM_OIT_STRICT_FP32", false, ShaderDefines.builder()
                .define("USE_FOG")
                .define("OIT")
                .define("OIT_ACCUMULATE")
                .build(), false, false)
        );

        for (Variant base : variants) {
            Variant v = new Variant(labelPrefix + base.name(), base.useV3(), base.defines(),
                base.expectFp16(), base.expectDiscard());
            String stage1Fsh = v.useV3()
                ? BorealiumShaderTransformer.transform(
                    BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, rawFsh, ShaderType.FRAGMENT, v.defines()
                )
                : rawFsh;

            String stage2Fsh = Shader2PipelineCoordinator.transformShader(
                BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, stage1Fsh, ShaderType.FRAGMENT, v.defines()
            );

            if (v.expectFp16()) {
                assertNotEquals(stage1Fsh, stage2Fsh, v.name() + " should receive AGX3_TEX_W16 FP16 transform");
                assertTrue(TerrainFp16Optimizer.isTrustedTerrainFp16Fragment(stage2Fsh),
                    v.name() + " must be registered as trusted FP16 terrain fragment");
                assertNotEquals(
                    TerrainSpirvOptimizer.MODE_OFF,
                    TerrainSpirvOptimizer.effectiveCacheMode(
                        BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, ShaderType.FRAGMENT, v.defines(), stage2Fsh, false
                    ),
                    v.name() + " FP16 terrain FS must remain eligible for TerrainSpirvOptimizer"
                );
            } else {
                assertEquals(stage1Fsh, stage2Fsh, v.name() + " OIT terrain FS must stay strictly untouched FP32");
                assertEquals(
                    TerrainSpirvOptimizer.MODE_OFF,
                    TerrainSpirvOptimizer.effectiveCacheMode(
                        BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, ShaderType.FRAGMENT, v.defines(), stage2Fsh, false
                    ),
                    v.name() + " OIT terrain FS must be excluded from TerrainSpirvOptimizer"
                );
            }

            String expandedFsh = resolveSodiumIncludes(stage2Fsh);
            byte[] spv = compileWithGlslcAndGlslang(v.name(), ShaderType.FRAGMENT, expandedFsh, v.defines(), true);

            TerrainSpirvOptimizer.SpirvInspection info = TerrainSpirvOptimizer.inspectSpirv(spv);
            assertTrue(info.valid(), v.name() + " SPIR-V must be structurally valid");
            assertEquals(0, info.earlyFragmentTestsCount(), v.name() + " must never emit EarlyFragmentTests");
            assertEquals(0, info.fragDepthBuiltInCount(), v.name() + " must never write FragDepth");
            assertTrue(info.opNameCount() > 0, v.name() + " must preserve OpName under -O -g");

            if (v.expectFp16()) {
                assertTrue(info.hasFloat16Capability() && info.float16TypeCount() > 0,
                    v.name() + " must emit OpCapability Float16 + OpTypeFloat 16");
                assertAllTextureSamplesNarrowToW16(spv, v.name());
                Path disPath = tempDir.resolve("fp16_check_" + v.name().replaceAll("[^a-zA-Z0-9_]", "_") + ".spv");
                Files.write(disPath, spv);
                assertFalse(runCmd(List.of("spirv-dis", "--no-color", disPath.toString())).contains("%v2half"),
                    v.name() + " must keep UV math strictly in FP32");
                // Run TerrainSpirvOptimizer (Tier-1 + Tier-2 spirv-opt -O) on FP16 SPIR-V
                TerrainSpirvOptimizer.OptimizationResult opt = TerrainSpirvOptimizer.optimize(
                    BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, ShaderType.FRAGMENT, v.defines(), stage2Fsh, spv
                );
                assertFalse(opt.degraded(), v.name() + " TerrainSpirvOptimizer must not degrade");
                assertTrue(TerrainSpirvOptimizer.validateWithSpirvVal(opt.bytes()),
                    v.name() + " post-optimized FP16 SPIR-V must pass spirv-val");
                assertAllTextureSamplesNarrowToW16(opt.bytes(), v.name() + "_post_spirv_opt");
            } else {
                assertEquals(0, info.float16TypeCount(), v.name() + " OIT SPIR-V must emit ZERO OpTypeFloat 16");
            }

            if (!v.expectDiscard()) {
                assertEquals(0, info.killOrDemoteCount(),
                    v.name() + " SOLID terrain must emit ZERO OpKill/OpDemote for full AGX3B TBDR HSR");
            }

            // Vertex shader paired check (only when V3 active)
            if (v.useV3()) {
                String vsh = resolveSodiumIncludes(BorealiumShaderTransformer.transform(
                    BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, rawVsh, ShaderType.VERTEX, v.defines()
                ));
                compileWithGlslcAndGlslang(v.name() + "_vs", ShaderType.VERTEX, vsh, v.defines(), true);
            }
        }
    }

    // =========================================================================
    // 5. All Newly Added Core Shaders (Paired VS+FS, W16 FP16, HSR Discard Strip)
    // =========================================================================

    @Test
    void allNewPairedAndFragmentOnlyCoreShadersCompileAndInspectCleanly() throws Exception {
        Map<String, String> optIncludes = allOptimizedMcIncludes();

        // Newly added paired VS+FS world core shaders
        record PairedSpec(String id, String relBase, List<Map<String, String>> variants) {}
        List<PairedSpec> pairedSpecs = List.of(
            new PairedSpec(NonTerrainShaderOptimizer.SHADER_TERRAIN, "core/terrain", List.of(
                Map.of(),
                Map.of("ALPHA_CUTOUT", "0.1"),
                Map.of("MULTIDRAW_TERRAIN", "", "ALPHA_CUTOUT", "0.5"),
                oitDefines("OIT_ACCUMULATE", false),
                oitDefines("OIT_TRANSMITTANCE", true)
            )),
            new PairedSpec(NonTerrainShaderOptimizer.SHADER_POSITION, "core/position", List.of(Map.of())),
            new PairedSpec(NonTerrainShaderOptimizer.SHADER_ENTITY_SHADOW, "core/rendertype_entity_shadow", List.of(
                Map.of(),
                oitDefines("OIT_ACCUMULATE", false),
                oitDefines("OIT_TRANSMITTANCE", true)
            )),
            new PairedSpec(NonTerrainShaderOptimizer.SHADER_CRUMBLING, "core/rendertype_crumbling", List.of(
                Map.of(),
                oitDefines("OIT_ACCUMULATE", false),
                oitDefines("OIT_TRANSMITTANCE", true)
            )),
            new PairedSpec(NonTerrainShaderOptimizer.SHADER_LEASH, "core/rendertype_leash", List.of(Map.of())),
            new PairedSpec(NonTerrainShaderOptimizer.SHADER_LIGHTNING, "core/rendertype_lightning", List.of(
                Map.of(),
                oitDefines("OIT_ACCUMULATE", false),
                oitDefines("OIT_TRANSMITTANCE", true)
            )),
            new PairedSpec(NonTerrainShaderOptimizer.SHADER_LINES, "core/rendertype_lines", List.of(
                Map.of(),
                oitDefines("OIT_ACCUMULATE", false),
                oitDefines("OIT_TRANSMITTANCE", true)
            ))
        );

        for (PairedSpec spec : pairedSpecs) {
            String rawVsh = vanillaShaders.get(spec.relBase() + ".vsh");
            String rawFsh = vanillaShaders.get(spec.relBase() + ".fsh");
            assertNotNull(rawVsh, "Missing " + spec.relBase() + ".vsh");
            assertNotNull(rawFsh, "Missing " + spec.relBase() + ".fsh");
            assertTrue(Shader2PipelineCoordinator.isPairedVanillaEligible(spec.id(), rawVsh, rawFsh),
                spec.id() + " must be paired-vanilla eligible");

            String optVsh = NonTerrainShaderOptimizer.transform(spec.id(), ShaderType.VERTEX, rawVsh, true, false);
            assertNotEquals(rawVsh, optVsh);
            String optFshFp16 = NonTerrainShaderOptimizer.transform(spec.id(), ShaderType.FRAGMENT, rawFsh, true, true);
            assertNotEquals(rawFsh, optFshFp16);
            String optFshFp32 = NonTerrainShaderOptimizer.transform(spec.id(), ShaderType.FRAGMENT, rawFsh, true, false);
            assertNotEquals(rawFsh, optFshFp32);

            // Trusted transformed fragment must be recognized by TerrainSpirvOptimizer post-compile mode
            assertTrue(NonTerrainShaderOptimizer.isTrustedTransformedFragment(spec.id(), optFshFp16));
            assertNotEquals(
                TerrainSpirvOptimizer.MODE_OFF,
                TerrainSpirvOptimizer.effectivePostCompileMode(spec.id(), ShaderType.FRAGMENT, ShaderDefines.EMPTY, optFshFp16, false),
                spec.id() + " non-OIT FS must qualify for post-compile Tier-1 SPIR-V opt"
            );

            int idx = 0;
            for (Map<String, String> defs : spec.variants()) {
                String tag = spec.relBase().replace('/', '_') + "_v" + (idx++);
                boolean isOit = defs.containsKey("OIT_ALPHA_ONLY") || defs.containsKey("OIT_ACCUMULATE");
                compileMcAndValidate(tag + "_vs", ShaderType.VERTEX, optVsh, optIncludes, defs);
                byte[] spv16 = compileMcAndValidate(tag + "_fs16", ShaderType.FRAGMENT, optFshFp16, optIncludes, defs);
                compileMcAndValidate(tag + "_fs32", ShaderType.FRAGMENT, optFshFp32, optIncludes, defs);

                TerrainSpirvOptimizer.SpirvInspection info = TerrainSpirvOptimizer.inspectSpirv(spv16);
                assertTrue(info.valid());
                assertEquals(0, info.earlyFragmentTestsCount());
                assertEquals(0, info.fragDepthBuiltInCount());
                if (isOit) {
                    assertEquals(0, info.float16TypeCount(), tag + " OIT variant must stay strictly FP32");
                } else {
                    assertTrue(info.hasFloat16Capability() && info.float16TypeCount() > 0,
                        tag + " non-OIT variant must emit OpCapability Float16 + OpTypeFloat 16");
                    assertAllTextureSamplesNarrowToW16IfPresent(spv16, tag);
                }
            }
        }

        // Fragment-only non-OIT FP16 shaders: beacon_beam & world_border
        for (String[] pair : new String[][]{
            {NonTerrainShaderOptimizer.SHADER_BEACON_BEAM, "core/rendertype_beacon_beam"},
            {NonTerrainShaderOptimizer.SHADER_WORLD_BORDER, "core/world_border"}
        }) {
            String raw = vanillaShaders.get(pair[1] + ".fsh");
            String opt = NonTerrainShaderOptimizer.transform(pair[0], ShaderType.FRAGMENT, raw, false, true);
            assertNotEquals(raw, opt);

            byte[] spvNormal = compileMcAndValidate(pair[1].replace('/', '_') + "_norm", ShaderType.FRAGMENT, opt, optIncludes, Map.of());
            TerrainSpirvOptimizer.SpirvInspection normInfo = TerrainSpirvOptimizer.inspectSpirv(spvNormal);
            assertTrue(normInfo.hasFloat16Capability() && normInfo.float16TypeCount() > 0);
            assertEquals(0, normInfo.earlyFragmentTestsCount());
            assertAllTextureSamplesNarrowToW16(spvNormal, pair[1]);

            byte[] spvOit = compileMcAndValidate(
                pair[1].replace('/', '_') + "_oit", ShaderType.FRAGMENT, opt, optIncludes, oitDefines("OIT_ACCUMULATE", false)
            );
            assertEquals(0, TerrainSpirvOptimizer.inspectSpirv(spvOit).float16TypeCount(),
                pair[0] + " OIT variant must stay strictly FP32");
        }

        // New GUI / HUD discard-strip shaders: position_tex & position_color (strictly FP32)
        String rawPosTex = vanillaShaders.get("core/position_tex.fsh");
        String optPosTex = NonTerrainShaderOptimizer.transform(
            NonTerrainShaderOptimizer.SHADER_POSITION_TEX, ShaderType.FRAGMENT, rawPosTex, false, true, true
        );
        assertFalse(optPosTex.contains("discard"));
        byte[] spvPosTex = compileMcAndValidate("position_tex_nodiscard", ShaderType.FRAGMENT, optPosTex, optIncludes, Map.of());
        TerrainSpirvOptimizer.SpirvInspection posTexInfo = TerrainSpirvOptimizer.inspectSpirv(spvPosTex);
        assertEquals(0, posTexInfo.killOrDemoteCount(), "position_tex discard-stripped SPIR-V must have 0 OpKill/OpDemote");
        assertEquals(0, posTexInfo.float16TypeCount(), "position_tex must stay strictly FP32");

        String rawPosColor = vanillaShaders.get("core/position_color.fsh");
        String optPosColor = NonTerrainShaderOptimizer.transform(
            NonTerrainShaderOptimizer.SHADER_POSITION_COLOR, ShaderType.FRAGMENT, rawPosColor, false, true, true
        );
        byte[] spvPosColorNonOit = compileMcAndValidate("position_color_nodiscard", ShaderType.FRAGMENT, optPosColor, optIncludes, Map.of());
        TerrainSpirvOptimizer.SpirvInspection posColorNonOitInfo = TerrainSpirvOptimizer.inspectSpirv(spvPosColorNonOit);
        assertEquals(0, posColorNonOitInfo.killOrDemoteCount(), "Non-OIT position_color discard-stripped must have 0 OpKill");
        assertEquals(0, posColorNonOitInfo.float16TypeCount(), "position_color must stay strictly FP32");

        byte[] spvPosColorOit = compileMcAndValidate(
            "position_color_oit", ShaderType.FRAGMENT, optPosColor, optIncludes, oitDefines("OIT_ACCUMULATE", false)
        );
        assertTrue(TerrainSpirvOptimizer.inspectSpirv(spvPosColorOit).killOrDemoteCount() > 0,
            "OIT position_color must retain discard");

        // Also verify upgraded entity, item, block, particle, end_portal narrow all texture returns to AGX3_TEX_W16
        for (String[] pair : new String[][]{
            {NonTerrainShaderOptimizer.SHADER_ENTITY, "core/entity"},
            {NonTerrainShaderOptimizer.SHADER_ITEM, "core/item"},
            {NonTerrainShaderOptimizer.SHADER_BLOCK, "core/block"},
            {NonTerrainShaderOptimizer.SHADER_PARTICLE, "core/particle"},
            {NonTerrainShaderOptimizer.SHADER_END_PORTAL, "core/rendertype_end_portal"},
            {NonTerrainShaderOptimizer.SHADER_GLINT, "core/glint"}
        }) {
            String raw = vanillaShaders.get(pair[1] + ".fsh");
            boolean paired = NonTerrainShaderOptimizer.supportsPairedVaryingPack(pair[0]);
            String opt = NonTerrainShaderOptimizer.transform(pair[0], ShaderType.FRAGMENT, raw, paired, true);
            Map<String, String> defs = NonTerrainShaderOptimizer.SHADER_END_PORTAL.equals(pair[0])
                ? Map.of("PORTAL_LAYERS", "15")
                : Map.of();
            byte[] spv = compileMcAndValidate(pair[1].replace('/', '_') + "_w16", ShaderType.FRAGMENT, opt, optIncludes, defs);
            assertAllTextureSamplesNarrowToW16(spv, pair[1]);
        }

        // Pipeline gate check for position_tex & position_color
        Identifier posTexId = Identifier.parse(NonTerrainShaderOptimizer.SHADER_POSITION_TEX);
        RenderPipeline posTexPipe = RenderPipeline.builder()
            .withLocation(Identifier.parse("minecraft:test_pos_tex_nodiscard"))
            .withVertexShader(posTexId)
            .withFragmentShader(posTexId)
            .withDepthStencilState(new DepthStencilState(CompareOp.ALWAYS_PASS, false))
            .withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT))
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
            .withVertexBinding(0, DefaultVertexFormat.POSITION_TEX)
            .build();
        assertTrue(Shader2PipelineCoordinator.isGuiDiscardStripPipelineEligible(posTexPipe));
    }

    // =========================================================================
    // 6. Tier-1 Pure-Java NoContraction Strip on Non-OIT World Fragments Only
    // =========================================================================

    @Test
    void broadenedPostCompileModeAllowsVerifiedWorldFragmentsAndExcludesVertexGuiOit() {
        String rawEntity = vanillaShaders.get("core/entity.fsh");
        String optEntity = NonTerrainShaderOptimizer.transform(
            NonTerrainShaderOptimizer.SHADER_ENTITY, ShaderType.FRAGMENT, rawEntity, true, true
        );

        // Verified non-OIT world fragment gets MODE_RELAXED_FS (Tier-1 pure-Java, NEVER CLI)
        assertEquals(
            TerrainSpirvOptimizer.MODE_RELAXED_FS,
            TerrainSpirvOptimizer.effectivePostCompileMode(
                NonTerrainShaderOptimizer.SHADER_ENTITY, ShaderType.FRAGMENT, ShaderDefines.EMPTY, optEntity, false
            )
        );

        // OIT, vertex, GUI, post, custom resource-pack override are strictly MODE_OFF
        assertEquals(
            TerrainSpirvOptimizer.MODE_OFF,
            TerrainSpirvOptimizer.effectivePostCompileMode(
                NonTerrainShaderOptimizer.SHADER_ENTITY, ShaderType.FRAGMENT,
                ShaderDefines.builder().define("OIT_ACCUMULATE").build(), optEntity, false
            )
        );
        assertEquals(
            TerrainSpirvOptimizer.MODE_OFF,
            TerrainSpirvOptimizer.effectivePostCompileMode(
                NonTerrainShaderOptimizer.SHADER_ENTITY, ShaderType.VERTEX, ShaderDefines.EMPTY, null, false
            )
        );
        assertEquals(
            TerrainSpirvOptimizer.MODE_OFF,
            TerrainSpirvOptimizer.effectivePostCompileMode(
                NonTerrainShaderOptimizer.SHADER_GUI, ShaderType.FRAGMENT, ShaderDefines.EMPTY, null, false
            )
        );
        assertEquals(
            TerrainSpirvOptimizer.MODE_OFF,
            TerrainSpirvOptimizer.effectivePostCompileMode(
                NonTerrainShaderOptimizer.SHADER_BOX_BLUR, ShaderType.FRAGMENT, ShaderDefines.EMPTY, null, false
            )
        );
        assertEquals(
            TerrainSpirvOptimizer.MODE_OFF,
            TerrainSpirvOptimizer.effectivePostCompileMode(
                NonTerrainShaderOptimizer.SHADER_ENTITY, ShaderType.FRAGMENT,
                ShaderDefines.EMPTY, rawEntity + "\n// custom resource pack\n", false
            )
        );
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private Map<String, String> allOptimizedMcIncludes() {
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
        map.put(
            SharedIncludeOptimizer.INCLUDE_MC_FOG,
            SharedIncludeOptimizer.transformInclude(
                SharedIncludeOptimizer.INCLUDE_MC_FOG,
                vanillaIncludes.get(SharedIncludeOptimizer.INCLUDE_MC_FOG)
            )
        );
        map.put(
            SharedIncludeOptimizer.INCLUDE_MC_TEXTURE_SAMPLING,
            SharedIncludeOptimizer.transformInclude(
                SharedIncludeOptimizer.INCLUDE_MC_TEXTURE_SAMPLING,
                vanillaIncludes.get(SharedIncludeOptimizer.INCLUDE_MC_TEXTURE_SAMPLING)
            )
        );
        return map;
    }

    private static Map<String, String> oitDefines(String stage, boolean alphaOnly) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("OIT", "");
        m.put("OIT_WAVELET_RANK", "2");
        m.put("OIT_COEFF_COUNT", "8");
        m.put("OIT_COEFF_ATTACHMENT_COUNT", "2");
        m.put("RENDERPEARL_DEPTH_IS_ZERO_TO_ONE", "");
        m.put(stage, "");
        if (alphaOnly) {
            m.put("OIT_ALPHA_ONLY", "");
        }
        return m;
    }

    private byte[] compileMcAndValidate(
        String label,
        ShaderType type,
        String glslSource,
        Map<String, String> includes,
        Map<String, String> defines
    ) throws Exception {
        String expanded = inlineMcIncludes(glslSource, includes);
        ShaderDefines.Builder db = ShaderDefines.builder();
        for (Map.Entry<String, String> e : defines.entrySet()) {
            if (e.getValue().isEmpty()) {
                db.define(e.getKey());
            } else {
                db.define(e.getKey(), e.getValue());
            }
        }
        return compileWithGlslcAndGlslang(label, type, expanded, db.build(), false);
    }

    private byte[] compileWithGlslcAndGlslang(
        String label,
        ShaderType type,
        String expandedSource,
        ShaderDefines defines,
        boolean sodiumVertexCompression
    ) throws Exception {
        String ext = type == ShaderType.VERTEX ? ".vert" : ".frag";
        Path srcFile = tempDir.resolve(label + ext);
        Path spvGlslc = tempDir.resolve(label + "_glslc.spv");
        Path spvGlslang = tempDir.resolve(label + "_glslang.spv");
        Files.writeString(srcFile, expandedSource, StandardCharsets.UTF_8);

        List<String> glslcCmd = new ArrayList<>();
        glslcCmd.add("glslc");
        glslcCmd.add("--target-env=vulkan1.2");
        glslcCmd.add("-fauto-bind-uniforms");
        glslcCmd.add("-fauto-map-locations");
        glslcCmd.add("-g");
        glslcCmd.add("-O");
        glslcCmd.add("-Werror");
        if (sodiumVertexCompression) {
            glslcCmd.add("-DUSE_VERTEX_COMPRESSION");
            glslcCmd.add("-DVERT_POS_SCALE=1.0");
            glslcCmd.add("-DVERT_POS_OFFSET=0.0");
            glslcCmd.add("-DVERT_TEX_SCALE=1.0");
        }
        for (String flag : defines.flags()) {
            glslcCmd.add("-D" + flag);
        }
        defines.values().forEach((k, v) -> glslcCmd.add("-D" + k + "=" + v));
        glslcCmd.add(srcFile.toString());
        glslcCmd.add("-o");
        glslcCmd.add(spvGlslc.toString());
        runCmd(glslcCmd);
        runCmd(List.of("spirv-val", "--target-env", "vulkan1.2", spvGlslc.toString()));

        List<String> glslangCmd = new ArrayList<>();
        glslangCmd.add("glslangValidator");
        glslangCmd.add("-V");
        glslangCmd.add("--target-env");
        glslangCmd.add("vulkan1.2");
        glslangCmd.add("--auto-map-bindings");
        glslangCmd.add("--auto-map-locations");
        if (sodiumVertexCompression) {
            glslangCmd.add("-DUSE_VERTEX_COMPRESSION");
            glslangCmd.add("-DVERT_POS_SCALE=1.0");
            glslangCmd.add("-DVERT_POS_OFFSET=0.0");
            glslangCmd.add("-DVERT_TEX_SCALE=1.0");
        }
        for (String flag : defines.flags()) {
            glslangCmd.add("-D" + flag);
        }
        defines.values().forEach((k, v) -> glslangCmd.add("-D" + k + "=" + v));
        glslangCmd.add(srcFile.toString());
        glslangCmd.add("-o");
        glslangCmd.add(spvGlslang.toString());
        runCmd(glslangCmd);
        runCmd(List.of("spirv-val", "--target-env", "vulkan1.2", spvGlslang.toString()));

        return Files.readAllBytes(spvGlslc);
    }

    private static String inlineMcIncludes(String source, Map<String, String> includes) {
        String current = VanillaShaderFingerprints.normalizeLineEndings(source);
        for (int pass = 0; pass < 8; pass++) {
            Matcher m = NAMESPACED_INCLUDE.matcher(current);
            if (!m.find()) {
                break;
            }
            StringBuffer sb = new StringBuffer();
            m.reset();
            while (m.find()) {
                String incId = m.group(1).trim() + ":" + m.group(2).trim();
                String body = includes.get(incId);
                assertNotNull(body, "Unresolved #include: " + incId);
                m.appendReplacement(sb, Matcher.quoteReplacement(VanillaShaderFingerprints.normalizeLineEndings(body)));
            }
            m.appendTail(sb);
            current = sb.toString();
        }
        return current;
    }

    private static String resolveSodiumIncludes(String source) throws IOException {
        Matcher m = NAMESPACED_INCLUDE.matcher(source);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String ns = m.group(1);
            String path = m.group(2);
            String inc;
            if ("minecraft".equals(ns) && "oit.glsl".equals(path)) {
                inc = "#ifdef OIT_ACCUMULATE\nvec4 sampleColorForAccumulation(vec4 c) { return c; }\n#endif\n"
                    + "#ifdef OIT_ALPHA_ONLY\nvoid executeAlphaOnlyPhase(float z, float a) {}\n#endif\n";
            } else {
                String raw = readClasspathText("/assets/" + ns + "/shaders/include/" + path);
                inc = Shader2PipelineCoordinator.transformIncludeSource(ns + ":" + path, raw);
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(resolveSodiumIncludes(inc)));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String readClasspathText(String resourcePath) throws IOException {
        try (InputStream is = Shader2Agx3bSuperOptTest.class.getResourceAsStream(resourcePath)) {
            assertNotNull(is, "Missing classpath resource: " + resourcePath);
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private void assertAllTextureSamplesNarrowToW16(byte[] spvBytes, String label) throws Exception {
        int texCount = countAndVerifyW16Samples(spvBytes, label);
        assertTrue(texCount > 0, label + " expected at least one OpImageSample* narrowed to AGX3_TEX_W16");
    }

    private void assertAllTextureSamplesNarrowToW16IfPresent(byte[] spvBytes, String label) throws Exception {
        countAndVerifyW16Samples(spvBytes, label);
    }

    /**
     * Disassembles {@code spvBytes} and verifies that EVERY {@code OpImageSample*} instruction
     * has its sole immediate SSA consumer as {@code OpFConvert %v4half %sample} — the exact pattern
     * Borealis Mesa's {@code agx_nir_opt_16bit_tex_returns} narrows to hardware {@code AGX3_TEX_W16}.
     */
    private int countAndVerifyW16Samples(byte[] spvBytes, String label) throws Exception {
        Path p = tempDir.resolve("w16_" + label.replaceAll("[^a-zA-Z0-9_]", "_") + ".spv");
        Files.write(p, spvBytes);
        String dis = runCmd(List.of("spirv-dis", "--no-color", p.toString()));
        List<String> lines = dis.lines().map(String::trim).filter(l -> !l.isEmpty() && !l.startsWith(";")).toList();
        int count = 0;
        for (String line : lines) {
            if (!line.contains(" = OpImageSample")) {
                continue;
            }
            count++;
            String sampleId = line.substring(0, line.indexOf('=')).trim();
            List<String> uses = new ArrayList<>();
            for (String other : lines) {
                int eq = other.indexOf('=');
                String rhs = eq >= 0 ? other.substring(eq + 1) : other;
                for (String tok : rhs.trim().split("\\s+")) {
                    if (sampleId.equals(tok)) {
                        uses.add(other);
                        break;
                    }
                }
            }
            assertEquals(1, uses.size(), label + " sample " + sampleId + " must have single use for AGX3_TEX_W16; uses=" + uses);
            assertTrue(
                uses.get(0).contains("OpFConvert %v4half " + sampleId),
                label + " sample " + sampleId + " must immediately convert via OpFConvert %v4half for AGX3_TEX_W16; got: " + uses.get(0)
            );
        }
        return count;
    }

    private static String runCmd(List<String> cmd) throws IOException, InterruptedException {
        Process proc = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int rc = proc.waitFor();
        assertEquals(0, rc, "Command failed (" + rc + "): " + String.join(" ", cmd) + "\n" + output);
        return output;
    }
}
