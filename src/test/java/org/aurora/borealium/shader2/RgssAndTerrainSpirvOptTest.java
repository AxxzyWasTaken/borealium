package org.aurora.borealium.shader2;

import com.mojang.renderpearl.api.pipeline.ShaderType;
import net.minecraft.client.renderer.ShaderDefines;
import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.config.BorealiumConfig;
import org.aurora.borealium.config.BorealiumPreset;
import org.aurora.borealium.shader.BorealiumShaderOptimizer;
import org.aurora.borealium.shader.BorealiumShaderTransformer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit and compiler-validation tests for Wave 4:
 * <ul>
 *   <li>Two-sided squared-derivative RGSS early-out boundary continuity, NaN/zero handling,
 *       and GLSL/SPIR-V compilation across all terrain variants.</li>
 *   <li>Terrain-only fragment SPIR-V {@code NoContraction} stripping, {@code spirv-opt -O},
 *       structural validation, corrupt-SPIR-V graceful fallback, session circuit breaker,
 *       stock content verification, strict non-terrain/vertex/OIT exclusion, and
 *       {@link SpirvDiskCache} version/mode/tool-tag key partitioning.</li>
 * </ul>
 */
final class RgssAndTerrainSpirvOptTest {
    private static final Pattern NAMESPACED_INCLUDE =
        Pattern.compile("^\\s*#include\\s+<([a-z0-9_.-]+):([^>]+)>\\s*$", Pattern.MULTILINE);
    private static final Pattern VALID_GLSL_IDENT = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*$");

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
        BorealiumMetrics.INSTANCE.setIrisShaderPackActive(false);
        Shader2Caps.resetForTesting();
        ShaderPackCompatGuard.resetForTesting();
        TerrainSpirvOptimizer.resetForTesting();
    }

    @AfterEach
    void tearDown() {
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
        BorealiumMetrics.INSTANCE.setIrisShaderPackActive(false);
        Shader2Caps.resetForTesting();
        ShaderPackCompatGuard.resetForTesting();
        TerrainSpirvOptimizer.resetForTesting();
    }

    // =========================================================================
    // Part 1: Two-Sided Squared-Derivative RGSS Early-Out
    // =========================================================================

    private enum RgssBranch { CLOSE_UP_FAST, FAR_SIDE_FAST, TRANSITION_MIX }

    private record RgssEval(float result, RgssBranch branch, boolean ranSampleNearest, boolean ranRgssTaps) {}

    private static float glslMaxNum(float a, float b) {
        if (Float.isNaN(a)) return b;
        if (Float.isNaN(b)) return a;
        return Math.max(a, b);
    }

    private static float glslSmoothstep(float edge0, float edge1, float x) {
        float t = Math.max(0.0f, Math.min(1.0f, (x - edge0) / (edge1 - edge0)));
        return t * t * (3.0f - 2.0f * t);
    }

    private static float glslMix(float a, float b, float t) {
        return a * (1.0f - t) + b * t;
    }

    private static float originalRgssModel(
        float dux, float duy, float dvx, float dvy,
        float px, float py,
        float nearestColor, float rgssColor
    ) {
        float tsx = (float) Math.sqrt(dux * dux + dvx * dvx);
        float tsy = (float) Math.sqrt(duy * duy + dvy * dvy);
        float maxTexelSize = Math.max(tsx, tsy);
        float minPixelSize = Math.min(px, py);
        float blendFactor = glslSmoothstep(minPixelSize * 1.0f, minPixelSize * 2.0f, maxTexelSize);
        if (blendFactor <= 0.0f) {
            return nearestColor;
        }
        return glslMix(nearestColor, rgssColor, blendFactor);
    }

    private static RgssEval squaredRgssModel(
        float dux, float duy, float dvx, float dvy,
        float px, float py,
        float nearestColor, float rgssColor,
        boolean useGlslMaxNum
    ) {
        float ts2x = dux * dux + dvx * dvx;
        float ts2y = duy * duy + dvy * dvy;
        float maxTexelSize2 = useGlslMaxNum ? glslMaxNum(ts2x, ts2y) : Math.max(ts2x, ts2y);
        float minPixelSize = Math.min(px, py);
        float minPixelSize2 = minPixelSize * minPixelSize;

        if (maxTexelSize2 <= minPixelSize2) {
            return new RgssEval(nearestColor, RgssBranch.CLOSE_UP_FAST, true, false);
        }
        if (maxTexelSize2 >= 4.0f * minPixelSize2) {
            return new RgssEval(rgssColor, RgssBranch.FAR_SIDE_FAST, false, true);
        }

        float tsx = (float) Math.sqrt(ts2x);
        float tsy = (float) Math.sqrt(ts2y);
        float maxTexelSize = useGlslMaxNum ? glslMaxNum(tsx, tsy) : Math.max(tsx, tsy);
        float blendFactor = glslSmoothstep(minPixelSize * 1.0f, minPixelSize * 2.0f, maxTexelSize);
        return new RgssEval(glslMix(nearestColor, rgssColor, blendFactor), RgssBranch.TRANSITION_MIX, true, true);
    }

    @Test
    void rgssSquaredThresholdsBoundaryContinuityAndZeroNanHandling() {
        float pixelSize = 1.0f / 2048.0f;
        float nearestColor = 0.25f;
        float rgssColor = 0.85f;

        // Required squared-ratio boundary sweep: 0.0, 0.99, 1.0, 1.01, 2.0, 3.99, 4.0, 4.01
        float[] squaredRatios = {0.0f, 0.5f, 0.99f, 1.0f, 1.0001f, 1.01f, 2.0f, 3.0f, 3.99f, 3.9999f, 4.0f, 4.01f, 16.0f};
        for (float r2 : squaredRatios) {
            float d = (float) Math.sqrt(r2) * pixelSize;
            float orig = originalRgssModel(d, 0.0f, 0.0f, 0.0f, pixelSize, pixelSize, nearestColor, rgssColor);
            RgssEval opt = squaredRgssModel(d, 0.0f, 0.0f, 0.0f, pixelSize, pixelSize, nearestColor, rgssColor, false);

            if (r2 <= 1.0f) {
                assertEquals(RgssBranch.CLOSE_UP_FAST, opt.branch(), "r^2=" + r2 + " must take close-up fast path");
                assertTrue(opt.ranSampleNearest());
                assertFalse(opt.ranRgssTaps());
                assertEquals(nearestColor, opt.result(), 0.0f);
                assertEquals(orig, opt.result(), 1e-6f, "r^2=" + r2 + " must match original");
            } else if (r2 >= 4.0f) {
                assertEquals(RgssBranch.FAR_SIDE_FAST, opt.branch(), "r^2=" + r2 + " must take far-side fast path");
                assertFalse(opt.ranSampleNearest(), "Far-side fast path must skip sampleNearest()");
                assertTrue(opt.ranRgssTaps());
                assertEquals(rgssColor, opt.result(), 0.0f);
                assertEquals(orig, opt.result(), 1e-6f, "r^2=" + r2 + " must match original");
            } else {
                assertEquals(RgssBranch.TRANSITION_MIX, opt.branch(), "r^2=" + r2 + " must take transition mix");
                assertTrue(opt.ranSampleNearest());
                assertTrue(opt.ranRgssTaps());
                assertEquals(
                    Float.floatToRawIntBits(orig),
                    Float.floatToRawIntBits(opt.result()),
                    "Transition band r^2=" + r2 + " must be bit-identical to original"
                );
            }
        }

        // Continuity across close-up (1.0) and far-side (4.0) boundaries
        float at099 = squaredRgssModel((float) Math.sqrt(0.99f) * pixelSize, 0f, 0f, 0f, pixelSize, pixelSize, nearestColor, rgssColor, false).result();
        float at100 = squaredRgssModel(pixelSize, 0f, 0f, 0f, pixelSize, pixelSize, nearestColor, rgssColor, false).result();
        float at101 = squaredRgssModel((float) Math.sqrt(1.01f) * pixelSize, 0f, 0f, 0f, pixelSize, pixelSize, nearestColor, rgssColor, false).result();
        assertTrue(Math.abs(at101 - at100) < 1e-3f && at099 == at100, "Close-up boundary must be smooth");

        float at399 = squaredRgssModel((float) Math.sqrt(3.99f) * pixelSize, 0f, 0f, 0f, pixelSize, pixelSize, nearestColor, rgssColor, false).result();
        float at400 = squaredRgssModel(2.0f * pixelSize, 0f, 0f, 0f, pixelSize, pixelSize, nearestColor, rgssColor, false).result();
        float at401 = squaredRgssModel((float) Math.sqrt(4.01f) * pixelSize, 0f, 0f, 0f, pixelSize, pixelSize, nearestColor, rgssColor, false).result();
        assertTrue(Math.abs(at400 - at399) < 1e-3f && at400 == at401, "Far-side boundary must be smooth");

        // Zero derivatives -> close-up fast path (never NaN, skips RGSS)
        RgssEval zeroEval = squaredRgssModel(0f, 0f, 0f, 0f, pixelSize, pixelSize, nearestColor, rgssColor, true);
        assertEquals(RgssBranch.CLOSE_UP_FAST, zeroEval.branch());
        assertEquals(nearestColor, zeroEval.result());

        // All-NaN derivatives -> neither early-out triggers (both comparisons false under IEEE 754)
        RgssEval allNanEval = squaredRgssModel(Float.NaN, Float.NaN, Float.NaN, Float.NaN, pixelSize, pixelSize, nearestColor, rgssColor, true);
        assertEquals(RgssBranch.TRANSITION_MIX, allNanEval.branch(), "All-NaN derivatives must not falsely trigger either early-out");

        // Single-axis NaN under GLSL/SPIR-V maxNum semantics selects the finite axis consistently
        RgssEval singleAxisNanClose = squaredRgssModel(Float.NaN, 0.5f * pixelSize, 0f, 0f, pixelSize, pixelSize, nearestColor, rgssColor, true);
        assertEquals(RgssBranch.CLOSE_UP_FAST, singleAxisNanClose.branch());
        RgssEval singleAxisNanFar = squaredRgssModel(Float.NaN, 3.0f * pixelSize, 0f, 0f, pixelSize, pixelSize, nearestColor, rgssColor, true);
        assertEquals(RgssBranch.FAR_SIDE_FAST, singleAxisNanFar.branch());
    }

    @Test
    void rgssCompilesCleanlyAcrossAllTerrainVariants() throws Exception {
        String rawVsh = readClasspathText("/assets/sodium/shaders/blocks/block_layer_opaque.vsh");
        String rawFsh = readClasspathText("/assets/sodium/shaders/blocks/block_layer_opaque.fsh");

        record Variant(String name, ShaderDefines defines) {}
        List<Variant> variants = List.of(
            new Variant("RGSS_SOLID_NO_FADE", ShaderDefines.builder()
                .define("USE_FOG")
                .define(BorealiumShaderOptimizer.DEFINE_V3)
                .define(BorealiumShaderOptimizer.DEFINE_FADE_NONE)
                .define(BorealiumShaderOptimizer.DEFINE_USE_RGSS)
                .define(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY)
                .build()),
            new Variant("RGSS_SOLID_FADE_FOG", ShaderDefines.builder()
                .define("USE_FOG")
                .define(BorealiumShaderOptimizer.DEFINE_V3)
                .define(BorealiumShaderOptimizer.DEFINE_FADE_FOG)
                .define(BorealiumShaderOptimizer.DEFINE_USE_RGSS)
                .define(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY)
                .build()),
            new Variant("RGSS_SOLID_FADE_BAYER", ShaderDefines.builder()
                .define("USE_FOG")
                .define(BorealiumShaderOptimizer.DEFINE_V3)
                .define(BorealiumShaderOptimizer.DEFINE_FADE_BAYER)
                .define(BorealiumShaderOptimizer.DEFINE_USE_RGSS)
                .define(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY)
                .build()),
            new Variant("RGSS_CUTOUT_01", ShaderDefines.builder()
                .define("USE_FOG")
                .define("ALPHA_CUTOUT", 0.1f)
                .define(BorealiumShaderOptimizer.DEFINE_V3)
                .define(BorealiumShaderOptimizer.DEFINE_FADE_NONE)
                .define(BorealiumShaderOptimizer.DEFINE_USE_RGSS)
                .define(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY)
                .build()),
            new Variant("RGSS_GREEDY_SOLID", ShaderDefines.builder()
                .define("USE_FOG")
                .define(BorealiumShaderOptimizer.DEFINE_V3)
                .define(BorealiumShaderOptimizer.DEFINE_FADE_NONE)
                .define(BorealiumShaderOptimizer.DEFINE_USE_RGSS)
                .define(BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED)
                .build()),
            new Variant("RGSS_GREEDY_CUTOUT_BAYER", ShaderDefines.builder()
                .define("USE_FOG")
                .define("ALPHA_CUTOUT", 0.5f)
                .define(BorealiumShaderOptimizer.DEFINE_V3)
                .define(BorealiumShaderOptimizer.DEFINE_FADE_BAYER)
                .define(BorealiumShaderOptimizer.DEFINE_USE_RGSS)
                .define(BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED)
                .build())
        );

        for (Variant v : variants) {
            Path vDir = Files.createDirectories(tempDir.resolve(v.name()));
            String xVsh = resolveIncludes(BorealiumShaderTransformer.transform(
                BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, rawVsh, ShaderType.VERTEX, v.defines()
            ));
            String xFsh = resolveIncludes(BorealiumShaderTransformer.transform(
                BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, rawFsh, ShaderType.FRAGMENT, v.defines()
            ));
            assertTrue(xFsh.contains("if (maxTexelSize2 <= minPixelSize2)"), v.name() + " missing close-up squared early-out");
            assertTrue(xFsh.contains("if (maxTexelSize2 >= 4.0 * minPixelSize2)"), v.name() + " missing far-side squared early-out");

            Path vertPath = Files.writeString(vDir.resolve("terrain.vert"), xVsh);
            Path fragPath = Files.writeString(vDir.resolve("terrain.frag"), xFsh);

            Path vkVert = vDir.resolve("terrain.vk.vert.spv");
            Path vkFrag = vDir.resolve("terrain.vk.frag.spv");
            runCmd(buildGlslangCmd(true, v.defines(), vertPath, vkVert));
            runCmd(List.of("spirv-val", "--target-env", "vulkan1.2", vkVert.toString()));
            runCmd(buildGlslangCmd(true, v.defines(), fragPath, vkFrag));
            runCmd(List.of("spirv-val", "--target-env", "vulkan1.2", vkFrag.toString()));

            Path glFrag = vDir.resolve("terrain.gl.frag.spv");
            runCmd(buildGlslangCmd(false, v.defines(), fragPath, glFrag));
            runCmd(List.of("spirv-val", "--target-env", "opengl4.5", glFrag.toString()));

            // Verify real Track 2 V3 transformed source passes content-aware eligibility!
            String rawV3Fsh = BorealiumShaderTransformer.transform(
                BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, rawFsh, ShaderType.FRAGMENT, v.defines()
            );
            assertNotEquals(
                TerrainSpirvOptimizer.MODE_OFF,
                TerrainSpirvOptimizer.effectiveCacheMode(
                    BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, ShaderType.FRAGMENT, v.defines(), rawV3Fsh, false
                ),
                v.name() + " real V3 transformed source must be eligible for terrain SPIR-V opt"
            );

            Path glslcFrag = vDir.resolve("terrain.glslc.frag.spv");
            runCmd(buildGlslcCmd(v.defines(), fragPath, glslcFrag));
            byte[] rawSpv = Files.readAllBytes(glslcFrag);
            TerrainSpirvOptimizer.OptimizationResult opt = TerrainSpirvOptimizer.optimize(
                BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, ShaderType.FRAGMENT, v.defines(), rawV3Fsh, rawSpv
            );
            assertTrue(opt.modified() && opt.spirvOptApplied(), v.name() + " must actually optimize real V3 terrain FS");
            assertFalse(opt.degraded(), v.name() + " optimizer must not degrade");
            assertTrue(TerrainSpirvOptimizer.isStructurallyValidSpirv(opt.bytes()));
            assertTrue(TerrainSpirvOptimizer.validateWithSpirvVal(opt.bytes()), v.name() + " optimized SPIR-V must pass spirv-val");
        }
    }

    // =========================================================================
    // Part 2: Terrain-Only Fragment SPIR-V Relaxed Math & spirv-opt -O
    // =========================================================================

    @Test
    void stripNoContractionOnRealSpirvPreservesAllOtherDecorationsAndPassesSpirvVal() throws Exception {
        String glsl = """
            #version 460 core
            layout(location = 0) in vec4 a;
            layout(location = 1) in vec4 b;
            layout(location = 2) in vec4 c;
            layout(location = 0) out vec4 fragColor;
            void main() {
                precise vec4 p1 = a * b + c;
                precise vec4 p2 = p1 * b - a;
                fragColor = p2;
            }
            """;
        Path fragPath = Files.writeString(tempDir.resolve("precise.frag"), glsl);
        Path spvPath = tempDir.resolve("precise.spv");
        runCmd(List.of("glslc", "--target-env=vulkan1.2", "-g", "-O0", fragPath.toString(), "-o", spvPath.toString()));

        byte[] rawSpv = Files.readAllBytes(spvPath);
        String beforeDis = runCmd(List.of("spirv-dis", "--no-color", spvPath.toString()));
        assertTrue(beforeDis.contains("NoContraction"), "Fixture shader must emit NoContraction");

        // Pure-Java NoContraction strip
        TerrainSpirvOptimizer.StripResult stripped = TerrainSpirvOptimizer.stripNoContraction(rawSpv);
        assertTrue(stripped.valid());
        assertTrue(stripped.strippedCount() >= 4, "Expected at least 4 NoContraction decorations stripped");
        assertEquals(rawSpv.length - stripped.strippedCount() * 12, stripped.bytes().length);
        assertTrue(TerrainSpirvOptimizer.validateWithSpirvVal(stripped.bytes()), "Stripped SPIR-V must pass spirv-val");

        Path strippedPath = Files.write(tempDir.resolve("precise.stripped.spv"), stripped.bytes());
        String afterDis = runCmd(List.of("spirv-dis", "--no-color", strippedPath.toString()));
        assertFalse(afterDis.contains("NoContraction"), "All NoContraction decorations must be removed");
        assertTrue(afterDis.contains("OpDecorate %a Location 0"), "Location decorations must be preserved");
        assertTrue(afterDis.contains("OpDecorate %fragColor Location 0"), "Output Location must be preserved");

        // Idempotent second pass (zero-copy fast path)
        TerrainSpirvOptimizer.StripResult second = TerrainSpirvOptimizer.stripNoContraction(stripped.bytes());
        assertTrue(second.valid());
        assertEquals(0, second.strippedCount());
        assertSame(stripped.bytes(), second.bytes());

        // Full optimize() on terrain FRAGMENT strips NoContraction + runs spirv-opt -O
        TerrainSpirvOptimizer.OptimizationResult opt = TerrainSpirvOptimizer.optimize(
            "sodium:blocks/block_layer_opaque", ShaderType.FRAGMENT, ShaderDefines.EMPTY, rawSpv
        );
        assertTrue(opt.modified());
        assertTrue(opt.noContractionStripped() >= 4);
        assertTrue(opt.spirvOptApplied(), "Expected spirv-opt -O to run on host");
        assertFalse(opt.degraded());
        assertTrue(TerrainSpirvOptimizer.validateWithSpirvVal(opt.bytes()));
        Path optPath = Files.write(tempDir.resolve("precise.opt.spv"), opt.bytes());
        String optDis = runCmd(List.of("spirv-dis", "--no-color", optPath.toString()));
        assertFalse(optDis.contains("NoContraction"));
        assertTrue(opt.bytes().length < rawSpv.length, "spirv-opt -O should shrink unoptimized SPIR-V");
    }

    @Test
    void vertexShaderIsStrictlyExcludedToPreventZFighting() throws Exception {
        String glsl = """
            #version 460 core
            layout(location = 0) in vec3 pos;
            invariant gl_Position;
            void main() {
                precise vec4 p = vec4(pos * 2.0 + 1.0, 1.0);
                gl_Position = p;
            }
            """;
        Path vertPath = Files.writeString(tempDir.resolve("inv.vert"), glsl);
        Path spvPath = tempDir.resolve("inv.vert.spv");
        runCmd(List.of("glslc", "--target-env=vulkan1.2", "-g", "-O0", vertPath.toString(), "-o", spvPath.toString()));

        byte[] rawSpv = Files.readAllBytes(spvPath);
        String beforeDis = runCmd(List.of("spirv-dis", "--no-color", spvPath.toString()));
        assertTrue(beforeDis.contains("Invariant"), "Fixture VS must emit Invariant");
        assertTrue(beforeDis.contains("NoContraction"), "Fixture VS must emit NoContraction");

        // Terrain VERTEX stage must be strictly excluded so gl_Position stays bit-identical across passes!
        assertFalse(TerrainSpirvOptimizer.isEligible("sodium:blocks/block_layer_opaque", ShaderType.VERTEX, ShaderDefines.EMPTY));
        assertFalse(TerrainSpirvOptimizer.isEligible("minecraft:core/terrain", ShaderType.VERTEX, ShaderDefines.EMPTY));
        assertEquals(
            TerrainSpirvOptimizer.MODE_OFF,
            TerrainSpirvOptimizer.effectiveCacheMode("sodium:blocks/block_layer_opaque", ShaderType.VERTEX, ShaderDefines.EMPTY)
        );

        TerrainSpirvOptimizer.OptimizationResult opt = TerrainSpirvOptimizer.optimize(
            "sodium:blocks/block_layer_opaque", ShaderType.VERTEX, ShaderDefines.EMPTY, rawSpv
        );
        assertFalse(opt.modified(), "Vertex shaders must be completely untouched");
        assertFalse(opt.spirvOptApplied(), "Vertex shaders must never invoke spirv-opt");
        assertEquals(0, opt.noContractionStripped(), "Vertex shaders must NEVER strip NoContraction");
        assertSame(rawSpv, opt.bytes(), "Vertex SPIR-V must return the exact original buffer reference");
    }

    @Test
    void realSodiumTerrainFragmentShrinksAndPreservesAllReflectionDecorationsWhileVertexUntouched() throws Exception {
        String rawVsh = readClasspathText("/assets/sodium/shaders/blocks/block_layer_opaque.vsh");
        String rawFsh = readClasspathText("/assets/sodium/shaders/blocks/block_layer_opaque.fsh");
        ShaderDefines defs = ShaderDefines.builder()
            .define("USE_FOG")
            .define(BorealiumShaderOptimizer.DEFINE_V3)
            .define(BorealiumShaderOptimizer.DEFINE_FADE_NONE)
            .define(BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST)
            .define(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY)
            .build();

        String xVsh = resolveIncludes(BorealiumShaderTransformer.transform(
            BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, rawVsh, ShaderType.VERTEX, defs
        ));
        String xFsh = resolveIncludes(BorealiumShaderTransformer.transform(
            BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, rawFsh, ShaderType.FRAGMENT, defs
        ));

        Path vPath = Files.writeString(tempDir.resolve("real.vert"), xVsh);
        Path fPath = Files.writeString(tempDir.resolve("real.frag"), xFsh);
        Path vSpv = tempDir.resolve("real.vert.spv");
        Path fSpv = tempDir.resolve("real.frag.spv");
        runCmd(buildGlslcCmd(defs, vPath, vSpv));
        runCmd(buildGlslcCmd(defs, fPath, fSpv));

        byte[] rawVert = Files.readAllBytes(vSpv);
        byte[] rawFrag = Files.readAllBytes(fSpv);

        TerrainSpirvOptimizer.OptimizationResult optVert = TerrainSpirvOptimizer.optimize(
            "sodium:blocks/block_layer_opaque", ShaderType.VERTEX, defs, rawVert
        );
        TerrainSpirvOptimizer.OptimizationResult optFrag = TerrainSpirvOptimizer.optimize(
            "sodium:blocks/block_layer_opaque", ShaderType.FRAGMENT, defs, rawFrag
        );

        // Vertex stage untouched
        assertFalse(optVert.modified());
        assertSame(rawVert, optVert.bytes());

        // Fragment stage shrunk by spirv-opt -O and preserves all reflection decorations
        assertTrue(optFrag.spirvOptApplied() && !optFrag.degraded());
        assertTrue(optFrag.bytes().length < rawFrag.length, "Expected FS SPIR-V size reduction");
        assertTrue(TerrainSpirvOptimizer.validateWithSpirvVal(optFrag.bytes()));

        Path fOptPath = Files.write(tempDir.resolve("real.frag.opt.spv"), optFrag.bytes());
        String fOptDis = runCmd(List.of("spirv-dis", "--no-color", fOptPath.toString()));
        assertTrue(fOptDis.contains("\"u_BlockTex\""), "Sampler OpName must survive spirv-opt");
        assertTrue(fOptDis.contains("\"u_Globals\""), "UBO OpName must survive spirv-opt");
        assertTrue(fOptDis.contains("DescriptorSet"), "DescriptorSet decorations must survive");
        assertTrue(fOptDis.contains("Binding"), "Binding decorations must survive");
    }

    @Test
    void stockVanillaTerrainSourceVerifiedAndResourcePackOverridesRejected() throws Exception {
        // Modified resource-pack terrain.fsh MUST be rejected when source is supplied
        String modifiedVanillaTerrainFsh = """
            #version 460 core
            layout(location = 0) out vec4 fragColor;
            void main() { fragColor = vec4(1.0); }
            """;
        assertFalse(
            TerrainSpirvOptimizer.isEligible(
                "minecraft:core/terrain", ShaderType.FRAGMENT, ShaderDefines.EMPTY, modifiedVanillaTerrainFsh
            ),
            "Modified resource-pack minecraft:core/terrain.fsh must be rejected"
        );

        // If reference MC 26.3 JAR is available, verify unmodified vanilla terrain.fsh matches fingerprint
        Path mcJar = Path.of("/tmp/borealium-ref/pack/mc-26.3.jar");
        if (Files.isRegularFile(mcJar)) {
            try (ZipFile zip = new ZipFile(mcJar.toFile())) {
                ZipEntry entry = zip.getEntry("assets/minecraft/shaders/core/terrain.fsh");
                assertNotNull(entry, "Expected assets/minecraft/shaders/core/terrain.fsh in reference JAR");
                String vanillaSrc;
                try (InputStream is = zip.getInputStream(entry)) {
                    vanillaSrc = new String(is.readAllBytes(), StandardCharsets.UTF_8);
                }
                assertTrue(
                    VanillaShaderFingerprints.isVanillaShader("minecraft:core/terrain", ShaderType.FRAGMENT, vanillaSrc),
                    "Unmodified MC 26.3 core/terrain.fsh must match registered SHA-256 fingerprint"
                );
                assertTrue(
                    TerrainSpirvOptimizer.isEligible("minecraft:core/terrain", ShaderType.FRAGMENT, ShaderDefines.EMPTY, vanillaSrc),
                    "Unmodified MC 26.3 core/terrain.fsh must be eligible"
                );
            }
        }

        // Stock Sodium terrain.fsh (untransformed, e.g. Track 2 OFF) is eligible, while body-only
        // overrides, companion patches, and precision-sensitive GLSL (gl_FragDepth/precise/invariant)
        // are strictly rejected even when Track 2 is disabled!
        String rawSodiumFsh = readClasspathText("/assets/sodium/shaders/blocks/block_layer_opaque.fsh");
        assertTrue(
            TerrainSpirvOptimizer.isStockSodiumTerrainFsh(rawSodiumFsh),
            "Classpath stock Sodium block_layer_opaque.fsh must match registered SHA-256"
        );
        assertTrue(
            TerrainSpirvOptimizer.isEligible("sodium:blocks/block_layer_opaque", ShaderType.FRAGMENT, ShaderDefines.EMPTY, rawSodiumFsh),
            "Unmodified stock Sodium terrain.fsh must be eligible even with Track 2 OFF"
        );

        // Body-only resource-pack override on Sodium terrain.fsh (Track 2 OFF) MUST be rejected
        String bodyModifiedSodium = rawSodiumFsh.replace("fragColor = ", "fragColor = vec4(1.0) * ");
        assertNotEquals(rawSodiumFsh, bodyModifiedSodium);
        assertFalse(
            TerrainSpirvOptimizer.isEligible("sodium:blocks/block_layer_opaque", ShaderType.FRAGMENT, ShaderDefines.EMPTY, bodyModifiedSodium),
            "Body-only resource-pack override on Sodium terrain.fsh must be rejected"
        );

        // Companion-patched Sodium terrain.fsh when Track 2 is OFF MUST be rejected
        String companionPatchedSodium = "uniform float u_CustomCompanionReveal;\n" + rawSodiumFsh;
        assertFalse(
            TerrainSpirvOptimizer.isEligible("sodium:blocks/block_layer_opaque", ShaderType.FRAGMENT, ShaderDefines.EMPTY, companionPatchedSodium),
            "Companion-patched Sodium terrain.fsh must be rejected even when Track 2 is OFF"
        );

        // Precision/depth-sensitive GLSL (gl_FragDepth / precise / invariant) MUST be rejected
        // even if a custom shader somehow bypassed transform()
        String withFragDepth = "void main() { gl_FragDepth = gl_FragCoord.z; }\n";
        assertFalse(
            TerrainSpirvOptimizer.isEligible("sodium:blocks/block_layer_opaque", ShaderType.FRAGMENT, ShaderDefines.EMPTY, withFragDepth),
            "Any terrain shader writing gl_FragDepth must be rejected"
        );
        String withPrecise = "void main() { precise float x = 1.0; }\n";
        assertFalse(
            TerrainSpirvOptimizer.isEligible("sodium:blocks/block_layer_opaque", ShaderType.FRAGMENT, ShaderDefines.EMPTY, withPrecise),
            "Any terrain shader using precise qualifier must be rejected"
        );

        // Real V3-transformed stock Sodium terrain FS MUST be eligible, while V3 + OIT or
        // custom companion main fallback MUST be rejected!
        ShaderDefines v3Defines = ShaderDefines.builder()
            .define("USE_FOG")
            .define(BorealiumShaderOptimizer.DEFINE_V3)
            .define(BorealiumShaderOptimizer.DEFINE_FADE_NONE)
            .define(BorealiumShaderOptimizer.DEFINE_USE_RGSS)
            .define(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY)
            .build();
        String v3Stock = BorealiumShaderTransformer.transform(
            BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, rawSodiumFsh, ShaderType.FRAGMENT, v3Defines
        );
        assertTrue(
            BorealiumShaderTransformer.isTrustedV3StandardTerrainFragment(v3Stock),
            "Real V3 standard-main transformed Sodium FS must be registered as trusted"
        );
        assertNotEquals(
            TerrainSpirvOptimizer.MODE_OFF,
            TerrainSpirvOptimizer.effectiveCacheMode(
                "sodium:blocks/block_layer_opaque", ShaderType.FRAGMENT, v3Defines, v3Stock, false
            ),
            "Real V3 standard-main transformed Sodium FS must produce non-OFF mode"
        );
        ShaderDefines v3OitDefines = v3Defines.withOverrides(ShaderDefines.builder().define("OIT_ACCUMULATE").build());
        assertEquals(
            TerrainSpirvOptimizer.MODE_OFF,
            TerrainSpirvOptimizer.effectiveCacheMode(
                "sodium:blocks/block_layer_opaque", ShaderType.FRAGMENT, v3OitDefines, v3Stock, false
            ),
            "Real V3 transformed Sodium FS with OIT_ACCUMULATE must be MODE_OFF"
        );
        String customMainSodium = rawSodiumFsh.replace(
            "vec4 color = u_UseRGSS ? sampleRGSS(u_BlockTex, v_TexCoord, u_TexelSize) : sampleNearest(u_BlockTex, v_TexCoord, u_TexelSize);",
            "vec2 wrappedUv = fract(v_TexCoord);\n    vec4 color = u_UseRGSS ? sampleRGSS(u_BlockTex, wrappedUv, u_TexelSize) : sampleNearest(u_BlockTex, wrappedUv, u_TexelSize);"
        );
        assertNotEquals(rawSodiumFsh, customMainSodium, "Expected custom-main replacement to apply");
        String v3CustomMain = BorealiumShaderTransformer.transform(
            BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, customMainSodium, ShaderType.FRAGMENT, v3Defines
        );
        assertFalse(
            BorealiumShaderTransformer.isTrustedV3StandardTerrainFragment(v3CustomMain),
            "Custom companion-main fallback must NOT be registered as trusted V3 standard main"
        );
        assertEquals(
            TerrainSpirvOptimizer.MODE_OFF,
            TerrainSpirvOptimizer.effectiveCacheMode(
                "sodium:blocks/block_layer_opaque", ShaderType.FRAGMENT, v3Defines, v3CustomMain, false
            ),
            "Custom companion-main fallback must be rejected (MODE_OFF)"
        );

        // Device-level explicitDepthRequired (macOS/MoltenVK) MUST exclude terrain SPIR-V opt
        assertFalse(
            TerrainSpirvOptimizer.isEligible("sodium:blocks/block_layer_opaque", ShaderType.FRAGMENT, ShaderDefines.EMPTY, rawSodiumFsh, true),
            "explicitDepthRequired=true must exclude terrain SPIR-V optimization"
        );
        assertEquals(
            TerrainSpirvOptimizer.MODE_OFF,
            TerrainSpirvOptimizer.effectiveCacheMode("sodium:blocks/block_layer_opaque", ShaderType.FRAGMENT, ShaderDefines.EMPTY, rawSodiumFsh, true)
        );
    }

    @Test
    void interruptedThreadDegradesWithoutTrippingSessionCircuitBreaker() {
        byte[] syntheticSpv = wordsToBytes(
            0x07230203, 0x00010500, 0, 10, 0,
            (3 << 16) | 71, 2, 42,
            (5 << 16) | 54, 1, 2, 0, 3,
            (1 << 16) | 56
        );
        TerrainSpirvOptimizer.setSpirvOptCliAvailableForTesting(true);
        assertFalse(TerrainSpirvOptimizer.isCliCircuitBroken());

        Thread.currentThread().interrupt();
        try {
            TerrainSpirvOptimizer.OptimizationResult res = TerrainSpirvOptimizer.optimizeWithMode(
                TerrainSpirvOptimizer.MODE_RELAXED_AND_SPIRV_OPT_FS, syntheticSpv
            );
            assertTrue(res.degraded(), "Interrupted CLI run must be marked degraded so cache is not poisoned");
            assertFalse(res.spirvOptApplied());
            assertTrue(Thread.currentThread().isInterrupted(), "Interrupt status must be preserved");
            assertFalse(TerrainSpirvOptimizer.isCliCircuitBroken(), "Thread interrupt must NOT permanently trip circuit breaker");
            assertEquals(0L, TerrainSpirvOptimizer.spirvOptFallbacks(), "Thread interrupt must not count as broken binary fallback");
        } finally {
            Thread.interrupted(); // Clear interrupt flag for subsequent JUnit assertions
        }
        assertTrue(TerrainSpirvOptimizer.isSpirvOptCliAvailable(), "CLI must remain available after transient interrupt");
    }

    @Test
    void togglingTerrainSpirvOptEvictsLiveShaderOptimizerPipelines() {
        BorealiumConfig cfg = new BorealiumConfig();
        BorealiumServices.setConfig(cfg);
        BorealiumServices.refreshFeatureBits();

        Map<net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass, com.mojang.renderpearl.api.pipeline.RenderPipeline> programs = new HashMap<>();
        Map<net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass, net.minecraft.client.renderer.oit.OitPipelineSet> oitPrograms = new HashMap<>();

        // Establish initial baseline key
        BorealiumShaderOptimizer.ensureUpToDate(programs, oitPrograms);
        programs.put(null, null); // Sentinel entry representing a cached live terrain pipeline
        assertEquals(1, programs.size());

        // Flip ONLY terrainSpirvOpt off (leaving Track 2 and all other flags identical)
        cfg.setTerrainSpirvOpt(false);
        BorealiumServices.refreshFeatureBits();
        BorealiumShaderOptimizer.ensureUpToDate(programs, oitPrograms);
        assertTrue(programs.isEmpty(), "Disabling terrainSpirvOpt must immediately evict live terrain pipelines");

        // Re-populate and flip back ON
        programs.put(null, null);
        cfg.setTerrainSpirvOpt(true);
        BorealiumServices.refreshFeatureBits();
        BorealiumShaderOptimizer.ensureUpToDate(programs, oitPrograms);
        assertTrue(programs.isEmpty(), "Re-enabling terrainSpirvOpt must immediately evict live terrain pipelines");
    }

    @Test
    void spirvDiskCacheRejectsAndDeletesStructurallyTruncated4ByteAlignedEntry() throws Exception {
        SpirvDiskCache cache = new SpirvDiskCache(tempDir.resolve("spv-cache"));
        String key = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789";
        // Valid 5-word SPIR-V header + truncated 4-word OpDecorate (only 3 words present -> 4-byte aligned, > 20 bytes!)
        byte[] truncated4ByteAligned = wordsToBytes(
            0x07230203, 0x00010500, 0, 10, 0,
            (4 << 16) | 71, 2, 30
        );
        Path entry = tempDir.resolve("spv-cache").resolve("ab").resolve(key + ".spv");
        Files.createDirectories(entry.getParent());
        Files.write(entry, truncated4ByteAligned);
        assertTrue(Files.isRegularFile(entry));

        assertNull(cache.load(key), "Structurally truncated 4-byte-aligned .spv file must be rejected");
        assertFalse(Files.exists(entry), "Corrupt cached .spv file must be auto-deleted on load");
    }

    @Test
    void truncatedAndCorruptSpirvGracefullyFallsBackWithoutThrowing() {
        byte[][] corruptInputs = new byte[][]{
            null,
            new byte[0],
            new byte[16],                                             // < 20 bytes
            new byte[22],                                             // not 4-byte aligned
            wordsToBytes(0xDEADBEEF, 0x00010500, 0, 10, 0),           // wrong magic
            wordsToBytes(0x03022307, 0x00010500, 0, 10, 0),           // big-endian magic
            wordsToBytes(0x07230203, 0x00000000, 0, 10, 0),           // major version 0
            wordsToBytes(0x07230203, 0xFF010500, 0, 10, 0),           // non-zero version top byte
            wordsToBytes(0x07230203, 0x00010500, 0, 0, 0),            // bound == 0
            wordsToBytes(0x07230203, 0x00010500, 0, 10, 1),           // schema != 0
            wordsToBytes(0x07230203, 0x00010500, 0, 10, 0, 0x00000047), // wordCount == 0 (loop trap)
            wordsToBytes(0x07230203, 0x00010500, 0, 10, 0, (4 << 16) | 71, 2, 30), // truncated mid-insn
            wordsToBytes(0x07230203, 0x00010500, 0, 10, 0, (3 << 16) | 71, 0, 42), // targetId == 0
            wordsToBytes(0x07230203, 0x00010500, 0, 10, 0, (3 << 16) | 71, 10, 42), // targetId >= bound
            wordsToBytes(0x07230203, 0x00010500, 0, 10, 0, (4 << 16) | 71, 2, 42, 0), // NoContraction wc != 3
            wordsToBytes(0x07230203, 0x00010500, 0, 10, 0, (5 << 16) | 54, 1, 2, 0, 3), // unclosed OpFunction
            wordsToBytes(0x07230203, 0x00010500, 0, 10, 0, (1 << 16) | 56), // stray OpFunctionEnd
            wordsToBytes(0x07230203, 0x00010500, 0, 10, 0,
                (5 << 16) | 54, 1, 2, 0, 3, (1 << 16) | 56, (3 << 16) | 71, 2, 42), // OpDecorate after OpFunction
            wordsToBytes(0x07230203, 0x00010500, 0, 10, 0),           // header-only (truncated before any OpFunction)
            wordsToBytes(0x07230203, 0x00010500, 0, 10, 0, (3 << 16) | 71, 2, 42) // decorations-only (no OpFunction)
        };

        for (int i = 0; i < corruptInputs.length; i++) {
            byte[] bad = corruptInputs[i];
            assertFalse(TerrainSpirvOptimizer.isStructurallyValidSpirv(bad), "Case #" + i + " must be rejected");
            TerrainSpirvOptimizer.StripResult sr = TerrainSpirvOptimizer.stripNoContraction(bad);
            assertFalse(sr.valid(), "Case #" + i + " strip must report invalid");
            assertEquals(0, sr.strippedCount());
            assertSame(bad, sr.bytes(), "Case #" + i + " must return original reference untouched");

            TerrainSpirvOptimizer.OptimizationResult or = TerrainSpirvOptimizer.optimize(
                "sodium:blocks/block_layer_opaque", ShaderType.FRAGMENT, ShaderDefines.EMPTY, bad
            );
            assertFalse(or.modified(), "Case #" + i + " optimize must not modify corrupt input");
            assertSame(bad, or.bytes());
        }
    }

    @Test
    void strictAllowlistExcludesOitSkyShadowPostGuiVertexAndModShaders() {
        // Allowed stock terrain FRAGMENT shaders (non-OIT)
        assertTrue(TerrainSpirvOptimizer.isEligible("sodium:blocks/block_layer_opaque", ShaderType.FRAGMENT, ShaderDefines.EMPTY));
        assertTrue(TerrainSpirvOptimizer.isEligible("sodium:blocks/block_layer_opaque.fsh", ShaderType.FRAGMENT, ShaderDefines.EMPTY));
        assertTrue(TerrainSpirvOptimizer.isEligible("minecraft:core/terrain", ShaderType.FRAGMENT, ShaderDefines.EMPTY));

        // Vertex shaders are strictly excluded (zero Z-fighting guarantee)
        assertFalse(TerrainSpirvOptimizer.isEligible("sodium:blocks/block_layer_opaque", ShaderType.VERTEX, ShaderDefines.EMPTY));
        assertFalse(TerrainSpirvOptimizer.isEligible("minecraft:core/terrain.vsh", ShaderType.VERTEX, ShaderDefines.EMPTY));

        // OIT, shadow, and explicit-depth defines on terrain MUST be excluded!
        List<ShaderDefines> forbiddenDefines = List.of(
            ShaderDefines.builder().define("OIT").build(),
            ShaderDefines.builder().define("OIT_ALPHA_ONLY").build(),
            ShaderDefines.builder().define("OIT_TRANSMITTANCE").build(),
            ShaderDefines.builder().define("OIT_ACCUMULATE").build(),
            ShaderDefines.builder().define("OIT_DEPTH_BOUNDS").build(),
            ShaderDefines.builder().define("OIT_WAVELET_RANK", 2).build(),
            ShaderDefines.builder().define("SHADOW_PASS").build(),
            ShaderDefines.builder().define("RENDERPEARL_EXPLICIT_DEPTH_INVARIANCE").build()
        );
        for (ShaderDefines d : forbiddenDefines) {
            assertFalse(
                TerrainSpirvOptimizer.isEligible("sodium:blocks/block_layer_opaque", ShaderType.FRAGMENT, d),
                "Terrain shader with precision-sensitive define must be excluded: " + d
            );
            assertFalse(
                TerrainSpirvOptimizer.isEligible("minecraft:core/terrain", ShaderType.FRAGMENT, d),
                "Vanilla terrain shader with precision-sensitive define must be excluded: " + d
            );
        }

        // Non-terrain shaders MUST be strictly excluded!
        String[] excludedShaders = {
            "minecraft:core/oit_composite",
            "minecraft:core/oit_depth_bounds_cull",
            "minecraft:core/sky",
            "minecraft:core/clouds",
            "minecraft:core/gui",
            "minecraft:core/position_tex_color",
            "minecraft:core/entity",
            "minecraft:core/item",
            "minecraft:core/block",
            "minecraft:core/particle",
            "minecraft:core/text",
            "minecraft:core/rendertype_end_portal",
            "minecraft:core/rendertype_crumbling",
            "minecraft:post/box_blur",
            "minecraft:post/entity_sobel",
            "minecraft:post/color_convolve",
            "polydium:core/terrain",
            "iris:gbuffers_terrain",
            "",
            null
        };
        byte[] syntheticSpv = wordsToBytes(
            0x07230203, 0x00010500, 0, 10, 0,
            (3 << 16) | 71, 2, 42,
            (5 << 16) | 54, 1, 2, 0, 3,
            (1 << 16) | 56
        );
        for (String name : excludedShaders) {
            assertFalse(TerrainSpirvOptimizer.isEligible(name, ShaderType.FRAGMENT, ShaderDefines.EMPTY), "Excluded: " + name);
            TerrainSpirvOptimizer.OptimizationResult res = TerrainSpirvOptimizer.optimize(
                name, ShaderType.FRAGMENT, ShaderDefines.EMPTY, syntheticSpv
            );
            assertFalse(res.modified(), "Excluded shader must be untouched: " + name);
            assertSame(syntheticSpv, res.bytes());
        }

        // External shader pack (Iris / Vitrail) excludes terrain SPIR-V opt
        ShaderPackCompatGuard.setProbeForTesting(new ShaderPackCompatGuard.Probe() {
            @Override public boolean isIrisLoaded() { return true; }
            @Override public boolean isIrisPackActive() { return true; }
            @Override public boolean isVitrailLoaded() { return false; }
            @Override public boolean isVitrailPackActive() { return false; }
        });
        assertFalse(TerrainSpirvOptimizer.isEligible("sodium:blocks/block_layer_opaque", ShaderType.FRAGMENT, ShaderDefines.EMPTY));
        ShaderPackCompatGuard.resetForTesting();

        // BorealiumConfig instant kill-switch + presets
        BorealiumConfig cfg = new BorealiumConfig();
        assertTrue(cfg.terrainSpirvOpt());
        BorealiumServices.setConfig(cfg);
        assertTrue(TerrainSpirvOptimizer.isEligible("sodium:blocks/block_layer_opaque", ShaderType.FRAGMENT, ShaderDefines.EMPTY));

        cfg.setTerrainSpirvOpt(false);
        BorealiumServices.refreshFeatureBits();
        assertFalse(TerrainSpirvOptimizer.isEligible("sodium:blocks/block_layer_opaque", ShaderType.FRAGMENT, ShaderDefines.EMPTY));

        cfg.applyPreset(BorealiumPreset.ULTRA_SAFE);
        BorealiumServices.refreshFeatureBits();
        assertFalse(cfg.terrainSpirvOpt());
        assertFalse(TerrainSpirvOptimizer.isEligible("sodium:blocks/block_layer_opaque", ShaderType.FRAGMENT, ShaderDefines.EMPTY));

        cfg.applyPreset(BorealiumPreset.BALANCED);
        BorealiumServices.refreshFeatureBits();
        assertTrue(cfg.terrainSpirvOpt());
        assertTrue(TerrainSpirvOptimizer.isEligible("sodium:blocks/block_layer_opaque", ShaderType.FRAGMENT, ShaderDefines.EMPTY));
    }

    @Test
    void missingSpirvOptBinaryDegradesGracefullyAndTripsSessionCircuitBreaker() {
        byte[] syntheticWithNoContraction = wordsToBytes(
            0x07230203, 0x00010500, 0, 10, 0,
            (3 << 16) | 71, 2, 42,
            (5 << 16) | 54, 1, 2, 0, 3,
            (1 << 16) | 56
        );
        TerrainSpirvOptimizer.setSpirvOptCliAvailableForTesting(true);
        TerrainSpirvOptimizer.setSpirvOptBinaryForTesting("/nonexistent/borealium-missing-spirv-opt");

        assertFalse(TerrainSpirvOptimizer.isCliCircuitBroken());
        TerrainSpirvOptimizer.OptimizationResult first = TerrainSpirvOptimizer.optimize(
            "sodium:blocks/block_layer_opaque", ShaderType.FRAGMENT, ShaderDefines.EMPTY, syntheticWithNoContraction
        );
        assertTrue(first.degraded(), "Failed CLI must mark result degraded so disk cache is not poisoned");
        assertFalse(first.spirvOptApplied());
        assertEquals(1, first.noContractionStripped(), "Pure-Java NoContraction strip must still succeed");
        assertTrue(first.modified());
        assertEquals(syntheticWithNoContraction.length - 12, first.bytes().length);
        assertEquals(1L, TerrainSpirvOptimizer.spirvOptFallbacks());

        // One-strike session circuit breaker must now be tripped
        assertTrue(TerrainSpirvOptimizer.isCliCircuitBroken(), "CLI failure must trip session circuit breaker");
        assertFalse(TerrainSpirvOptimizer.isSpirvOptCliAvailable(), "Tripped circuit breaker must disable CLI availability");
        assertEquals(
            TerrainSpirvOptimizer.MODE_RELAXED_FS,
            TerrainSpirvOptimizer.effectiveCacheMode("sodium:blocks/block_layer_opaque", ShaderType.FRAGMENT, ShaderDefines.EMPTY)
        );

        // Subsequent optimizeWithMode(MODE_RELAXED_AND_SPIRV_OPT_FS) must short-circuit without spawning again
        TerrainSpirvOptimizer.OptimizationResult second = TerrainSpirvOptimizer.optimizeWithMode(
            TerrainSpirvOptimizer.MODE_RELAXED_AND_SPIRV_OPT_FS, syntheticWithNoContraction
        );
        assertTrue(second.degraded());
        assertFalse(second.spirvOptApplied());
        assertEquals(1L, TerrainSpirvOptimizer.spirvOptFallbacks(), "Circuit breaker must prevent repeated CLI spawns");
    }

    @Test
    void spirvDiskCacheVersionBumpModeAndToolVersionKeyPartitioning() {
        String src = "#version 460 core\nvoid main() {}\n";

        // Version bump auto-invalidates old p2f4-v4 cache entries
        assertEquals("p2f5-v5", Shader2Caps.BOREALIUM_SHADER_REV);
        String oldRevKey = SpirvDiskCache.computeKey(
            Shader2Caps.MC_VERSION, "p2f4-v4", "sodium:blocks/block_layer_opaque",
            ShaderType.FRAGMENT, true, true, false, 0, false, false,
            TerrainSpirvOptimizer.MODE_OFF, "", ShaderDefines.EMPTY, src, ""
        );
        String newRevKey = SpirvDiskCache.computeKey(
            Shader2Caps.MC_VERSION, Shader2Caps.BOREALIUM_SHADER_REV, "sodium:blocks/block_layer_opaque",
            ShaderType.FRAGMENT, true, true, false, 0, false, false,
            TerrainSpirvOptimizer.MODE_OFF, "", ShaderDefines.EMPTY, src, ""
        );
        assertNotEquals(oldRevKey, newRevKey, "BOREALIUM_SHADER_REV bump must invalidate old cache keys");

        // All terrain SPIR-V optimization modes produce distinct cache keys
        String kOff = SpirvDiskCache.computeKey(
            Shader2Caps.MC_VERSION, Shader2Caps.BOREALIUM_SHADER_REV, "sodium:blocks/block_layer_opaque",
            ShaderType.FRAGMENT, true, true, false, 0, false, false,
            TerrainSpirvOptimizer.MODE_OFF, "", ShaderDefines.EMPTY, src, ""
        );
        String kRelaxed = SpirvDiskCache.computeKey(
            Shader2Caps.MC_VERSION, Shader2Caps.BOREALIUM_SHADER_REV, "sodium:blocks/block_layer_opaque",
            ShaderType.FRAGMENT, true, true, false, 0, false, false,
            TerrainSpirvOptimizer.MODE_RELAXED_FS, "", ShaderDefines.EMPTY, src, ""
        );
        String kCliV1 = SpirvDiskCache.computeKey(
            Shader2Caps.MC_VERSION, Shader2Caps.BOREALIUM_SHADER_REV, "sodium:blocks/block_layer_opaque",
            ShaderType.FRAGMENT, true, true, false, 0, false, false,
            TerrainSpirvOptimizer.MODE_RELAXED_AND_SPIRV_OPT_FS, "aaaa1111", ShaderDefines.EMPTY, src, ""
        );
        String kCliV2 = SpirvDiskCache.computeKey(
            Shader2Caps.MC_VERSION, Shader2Caps.BOREALIUM_SHADER_REV, "sodium:blocks/block_layer_opaque",
            ShaderType.FRAGMENT, true, true, false, 0, false, false,
            TerrainSpirvOptimizer.MODE_RELAXED_AND_SPIRV_OPT_FS, "bbbb2222", ShaderDefines.EMPTY, src, ""
        );
        assertNotEquals(kOff, kRelaxed);
        assertNotEquals(kOff, kCliV1);
        assertNotEquals(kRelaxed, kCliV1);
        assertNotEquals(kCliV1, kCliV2, "Upgrading spirv-opt version tag must invalidate cached SPIR-V");

        // Stamp mask partitions downstream caches (Polydium) on terrain FRAGMENT shaders only
        TerrainSpirvOptimizer.setSpirvOptCliAvailableForTesting(true);
        TerrainSpirvOptimizer.setSpirvOptVersionTagForTesting("deadbeef");
        int terrainFsMaskOn = Shader2PipelineCoordinator.computeCacheStampMask(
            "sodium:blocks/block_layer_opaque", ShaderType.FRAGMENT, ShaderDefines.EMPTY, null
        );
        assertNotEquals(0, terrainFsMaskOn & Shader2PipelineCoordinator.STAMP_BIT_TERRAIN_SPIRV_OPT);
        assertNotEquals(0, terrainFsMaskOn & Shader2PipelineCoordinator.STAMP_BIT_TERRAIN_SPIRV_CLI);

        // Stamp macro identifier must include version tag and remain a valid GLSL macro identifier
        ShaderDefines stampedV1 = Shader2PipelineCoordinator.stampCacheDefines(
            "sodium:blocks/block_layer_opaque", ShaderType.FRAGMENT, ShaderDefines.EMPTY, null
        );
        String macroV1 = stampedV1.flags().stream()
            .filter(f -> f.startsWith(Shader2PipelineCoordinator.CACHE_STAMP_PREFIX))
            .findFirst().orElseThrow();
        assertTrue(macroV1.endsWith("_deadbeef"), "Expected version tag suffix in stamp: " + macroV1);
        assertTrue(VALID_GLSL_IDENT.matcher(macroV1).matches(), "Stamp macro must be a valid GLSL identifier: " + macroV1);

        TerrainSpirvOptimizer.setSpirvOptVersionTagForTesting("cafebabe");
        ShaderDefines stampedV2 = Shader2PipelineCoordinator.stampCacheDefines(
            "sodium:blocks/block_layer_opaque", ShaderType.FRAGMENT, ShaderDefines.EMPTY, null
        );
        assertNotEquals(stampedV1, stampedV2, "Different spirv-opt version tags must produce distinct Polydium stamps");
        assertEquals(
            TerrainSpirvOptimizer.MODE_RELAXED_AND_SPIRV_OPT_FS,
            Shader2PipelineCoordinator.extractStampedTerrainSpirvMode(stampedV1)
        );
        assertEquals(-1, Shader2PipelineCoordinator.extractStampedTerrainSpirvMode(ShaderDefines.EMPTY));

        // Terrain VERTEX, OIT terrain, and non-terrain shaders must NOT carry terrain SPIR-V stamp bits
        int terrainVsMask = Shader2PipelineCoordinator.computeCacheStampMask(
            "sodium:blocks/block_layer_opaque", ShaderType.VERTEX, ShaderDefines.EMPTY, null
        );
        assertEquals(0, terrainVsMask & Shader2PipelineCoordinator.STAMP_BIT_TERRAIN_SPIRV_OPT);
        assertEquals(0, terrainVsMask & Shader2PipelineCoordinator.STAMP_BIT_TERRAIN_SPIRV_CLI);

        int oitTerrainMask = Shader2PipelineCoordinator.computeCacheStampMask(
            "sodium:blocks/block_layer_opaque", ShaderType.FRAGMENT,
            ShaderDefines.builder().define("OIT_ACCUMULATE").build(), null
        );
        assertEquals(0, oitTerrainMask & Shader2PipelineCoordinator.STAMP_BIT_TERRAIN_SPIRV_OPT);

        int skyMask = Shader2PipelineCoordinator.computeCacheStampMask(
            "minecraft:core/sky", ShaderType.FRAGMENT, ShaderDefines.EMPTY, null
        );
        assertEquals(0, skyMask & Shader2PipelineCoordinator.STAMP_BIT_TERRAIN_SPIRV_OPT);

        Shader2Caps.setTerrainSpirvOptForTesting(false);
        int terrainMaskOff = Shader2PipelineCoordinator.computeCacheStampMask(
            "sodium:blocks/block_layer_opaque", ShaderType.FRAGMENT, ShaderDefines.EMPTY, null
        );
        assertEquals(0, terrainMaskOff & Shader2PipelineCoordinator.STAMP_BIT_TERRAIN_SPIRV_OPT);
        assertNotEquals(terrainFsMaskOn, terrainMaskOff);
    }

    // --- Helpers ---

    private static byte[] wordsToBytes(int... words) {
        ByteBuffer buf = ByteBuffer.allocate(words.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int w : words) {
            buf.putInt(w);
        }
        return buf.array();
    }

    private static List<String> buildGlslangCmd(boolean vulkan, ShaderDefines defines, Path src, Path outSpv) {
        List<String> cmd = new ArrayList<>();
        cmd.add("glslangValidator");
        cmd.add(vulkan ? "-V" : "-G");
        cmd.add("--target-env");
        cmd.add(vulkan ? "vulkan1.2" : "opengl");
        cmd.add("--auto-map-bindings");
        cmd.add("--auto-map-locations");
        cmd.add("-DUSE_VERTEX_COMPRESSION");
        cmd.add("-DVERT_POS_SCALE=1.0");
        cmd.add("-DVERT_POS_OFFSET=0.0");
        cmd.add("-DVERT_TEX_SCALE=1.0");
        for (String flag : defines.flags()) {
            cmd.add("-D" + flag);
        }
        defines.values().forEach((k, v) -> cmd.add("-D" + k + "=" + v));
        cmd.add("-o");
        cmd.add(outSpv.toString());
        cmd.add(src.toString());
        return cmd;
    }

    private static List<String> buildGlslcCmd(ShaderDefines defines, Path src, Path outSpv) {
        List<String> cmd = new ArrayList<>();
        cmd.add("glslc");
        cmd.add("--target-env=vulkan1.2");
        cmd.add("-fauto-bind-uniforms");
        cmd.add("-fauto-map-locations");
        cmd.add("-Werror");
        cmd.add("-g");
        cmd.add("-O0");
        cmd.add("-DUSE_VERTEX_COMPRESSION");
        cmd.add("-DVERT_POS_SCALE=1.0");
        cmd.add("-DVERT_POS_OFFSET=0.0");
        cmd.add("-DVERT_TEX_SCALE=1.0");
        for (String flag : defines.flags()) {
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
        try (InputStream is = RgssAndTerrainSpirvOptTest.class.getResourceAsStream(resourcePath)) {
            assertNotNull(is, "Missing classpath resource: " + resourcePath);
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
