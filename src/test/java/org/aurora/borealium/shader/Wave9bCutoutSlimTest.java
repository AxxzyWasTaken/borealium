package org.aurora.borealium.shader;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.resources.Identifier;
import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.compat.BorealiumMixinPlugin;
import org.aurora.borealium.renderopt.CutoutMeshScanAccess;
import org.aurora.borealium.renderopt.PreparedPassDraws;
import org.aurora.borealium.renderopt.RenderOptConfig;
import org.aurora.borealium.shader2.Shader2Caps;
import org.aurora.borealium.shader2.ShaderPackCompatGuard;
import org.aurora.borealium.shader2.TerrainFp16Optimizer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lwjgl.system.MemoryUtil;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive verification suite for Wave 9B-1:
 * <ol>
 *   <li>Startup kill-switch {@code -Dborealium.splitNonGreedyCutout} and mixin gating.</li>
 *   <li>Per-section / per-region {@link CutoutGreedyTracker} tracking, off-heap vertex scanning,
 *       fail-safe fallback on untracked/uncertain/malformed inputs, rebuild &amp; unload recovery,
 *       and {@link PreparedPassDraws} epoch invalidation.</li>
 *   <li>Slim non-greedy {@code CUTOUT} companion pipelines and interaction with {@code NO_FADE}
 *       so settled + clean {@code CUTOUT} regions get both wins in a single pipeline.</li>
 *   <li>End-to-end GLSL transformation, {@link TerrainFp16Optimizer}, {@code glslc},
 *       {@code spirv-val}, and {@code spirv-dis} proof on greedy-meshing-patched Sodium 0.9.4
 *       terrain shaders (zero greedy unpack, zero derivatives, 1 texture sample, {@code vec3 v_Color}).</li>
 * </ol>
 */
final class Wave9bCutoutSlimTest {
    private static final Pattern NAMESPACED_INCLUDE =
        Pattern.compile("^\\s*#include\\s+<([a-z0-9_.-]+):([^>]+)>\\s*$", Pattern.MULTILINE);
    private static final Pattern SPIRV_ALU_INSTR = Pattern.compile(
        "= Op(FAdd|FSub|FMul|FDiv|FNegate|VectorTimesScalar|ExtInst|Bitwise\\w+|Shift\\w+|IAdd|ISub|IMul|INotEqual"
            + "|IEqual|FOrd\\w+|Select|Convert\\w+|DPdx|DPdy|FConvert|Dot|CompositeExtract|CompositeConstruct)\\b");
    private static final Pattern SPIRV_TEX_SAMPLE = Pattern.compile(
        "= OpImageSample(ImplicitLod|ExplicitLod|DrefImplicitLod|DrefExplicitLod)\\b");

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
        BorealiumMetrics.INSTANCE.setIrisShaderPackActive(false);
        RenderOptConfig.setSplitNonGreedyCutoutForTesting(null);
        ShaderPackCompatGuard.resetForTesting();
        Shader2Caps.resetForTesting();
        BorealiumShaderOptimizer.resetForTesting();
        CutoutGreedyTracker.clearAll();
    }

    @AfterEach
    void tearDown() {
        RenderOptConfig.setSplitNonGreedyCutoutForTesting(null);
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
        BorealiumMetrics.INSTANCE.setIrisShaderPackActive(false);
        ShaderPackCompatGuard.resetForTesting();
        Shader2Caps.resetForTesting();
        BorealiumShaderOptimizer.resetForTesting();
        CutoutGreedyTracker.clearAll();
    }

    @Test
    void killSwitchDefaultParsingAndGating() {
        assertTrue(RenderOptConfig.isSplitNonGreedyCutoutEnabled(),
            "splitNonGreedyCutout must default to true");
        assertTrue(RenderOptConfig.parseSplitNonGreedyCutout(null));
        assertTrue(RenderOptConfig.parseSplitNonGreedyCutout(""));
        assertTrue(RenderOptConfig.parseSplitNonGreedyCutout("true"));
        assertFalse(RenderOptConfig.parseSplitNonGreedyCutout("false"));
        assertFalse(RenderOptConfig.parseSplitNonGreedyCutout("FALSE"));
        assertFalse(RenderOptConfig.parseSplitNonGreedyCutout("0"));
        assertFalse(RenderOptConfig.parseSplitNonGreedyCutout("off"));

        assertTrue(BorealiumShaderOptimizer.isSplitNonGreedyCutoutActive());

        // Kill-switch OFF disables active splitting and suppresses companion pipeline creation
        RenderOptConfig.setSplitNonGreedyCutoutForTesting(false);
        assertFalse(BorealiumShaderOptimizer.isSplitNonGreedyCutoutActive());
        RenderPipeline baseCutout = buildStubCutoutPipeline(
            "cutout_greedy_bayer",
            BorealiumShaderOptimizer.DEFINE_V3,
            BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED,
            BorealiumShaderOptimizer.DEFINE_FADE_BAYER,
            BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST
        );
        assertNull(BorealiumShaderOptimizer.getOrCreateSlimCutoutPipeline(baseCutout, false));
        assertNull(BorealiumShaderOptimizer.getOrCreateSlimCutoutPipeline(baseCutout, true));

        // Kill-switch ON, external shader pack active -> disabled
        RenderOptConfig.setSplitNonGreedyCutoutForTesting(true);
        BorealiumMetrics.INSTANCE.setIrisShaderPackActive(true);
        assertFalse(BorealiumShaderOptimizer.isSplitNonGreedyCutoutActive());
        BorealiumMetrics.INSTANCE.setIrisShaderPackActive(false);
        assertTrue(BorealiumShaderOptimizer.isSplitNonGreedyCutoutActive());

        // New renderopt cutout mixins require Sodium and stay active under Polydium+Sodium
        String[] cutoutMixins = {
            "org.aurora.borealium.mixin.renderopt.BuiltSectionMeshPartsCutoutMixin",
            "org.aurora.borealium.mixin.renderopt.ChunkBuilderMeshingTaskCutoutMixin",
            "org.aurora.borealium.mixin.renderopt.RenderRegionCutoutMixin",
            "org.aurora.borealium.mixin.renderopt.RenderRegionManagerCutoutMixin"
        };
        Set<String> sodiumOnly = Set.of("sodium");
        Set<String> polydiumAndSodium = Set.of("polydium", "sodium");
        for (String mixin : cutoutMixins) {
            assertFalse(BorealiumMixinPlugin.shouldApplyMixin(mixin, id -> false),
                mixin + " must require sodium");
            assertFalse(BorealiumMixinPlugin.shouldApplyMixin(mixin, "polydium"::equals),
                mixin + " must require sodium under polydium-only");
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, sodiumOnly::contains),
                mixin + " must apply with standalone sodium");
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, polydiumAndSodium::contains),
                mixin + " must stay active under polydium+sodium");
        }
    }

    @Test
    void cutoutTrackerStateTransitionsRebuildUnloadUncertainAndFailSafe() {
        // Untracked region MUST fail safe to greedy (false)
        assertFalse(CutoutGreedyTracker.isRegionClean(0));
        assertFalse(CutoutGreedyTracker.isRegionClean(5));
        assertFalse(CutoutGreedyTracker.isRegionClean(-1));
        assertFalse(CutoutGreedyTracker.isRenderListClean(5, null));

        // Removing a section from an untracked region must NOT promote it to tracked/clean
        CutoutGreedyTracker.recordSectionRemoved(5, 3);
        assertFalse(CutoutGreedyTracker.isRegionClean(5));

        long e0 = CutoutGreedyTracker.epoch();

        // Recording clean sections in region 2 -> clean (slim)
        CutoutGreedyTracker.recordSectionClean(2, 0);
        CutoutGreedyTracker.recordSectionClean(2, 17);
        assertTrue(CutoutGreedyTracker.isRegionClean(2));
        assertTrue(CutoutGreedyTracker.isRenderListClean(2, null));
        assertEquals(0, CutoutGreedyTracker.totalFullSections());
        long e1 = CutoutGreedyTracker.epoch();
        assertTrue(e1 > e0, "Tracking transition must bump epoch");

        // Adding a greedy CUTOUT section -> switches to full greedy pipeline
        CutoutGreedyTracker.recordSectionNeedsFull(2, 17);
        assertFalse(CutoutGreedyTracker.isRegionClean(2));
        assertFalse(CutoutGreedyTracker.isRenderListClean(2, null));
        assertEquals(1, CutoutGreedyTracker.totalFullSections());
        long e2 = CutoutGreedyTracker.epoch();
        assertTrue(e2 > e1, "Clean -> full transition must bump epoch");

        // Multi-region isolation: region 9 stays clean while region 2 is full
        CutoutGreedyTracker.recordSectionClean(9, 4);
        assertTrue(CutoutGreedyTracker.isRegionClean(9));
        assertFalse(CutoutGreedyTracker.isRegionClean(2));

        // Adding a second greedy section in region 2
        CutoutGreedyTracker.recordSectionNeedsFull(2, 200);
        assertEquals(2, CutoutGreedyTracker.totalFullSections());

        // Rebuilding section 17 to clean leaves section 200 still full -> still greedy
        CutoutGreedyTracker.recordSectionClean(2, 17);
        assertFalse(CutoutGreedyTracker.isRegionClean(2));
        assertEquals(1, CutoutGreedyTracker.totalFullSections());

        // Unloading section 200 -> region 2 returns to clean (slim)!
        long eBeforeUnload = CutoutGreedyTracker.epoch();
        CutoutGreedyTracker.recordSectionRemoved(2, 200);
        assertTrue(CutoutGreedyTracker.isRegionClean(2));
        assertEquals(0, CutoutGreedyTracker.totalFullSections());
        assertTrue(CutoutGreedyTracker.epoch() > eBeforeUnload);

        // Uncertain fallback overrides clean count until region clear
        CutoutGreedyTracker.recordRegionUncertain(2);
        assertFalse(CutoutGreedyTracker.isRegionClean(2));
        assertEquals(1, CutoutGreedyTracker.totalUncertainRegions());

        // Region delete resets recycled region ID back to untracked (fail-safe)
        CutoutGreedyTracker.recordRegionClear(2);
        assertFalse(CutoutGreedyTracker.isRegionClean(2));
        assertEquals(0, CutoutGreedyTracker.totalUncertainRegions());
        assertTrue(CutoutGreedyTracker.isRegionClean(9), "Clearing region 2 must not disturb region 9");

        // Clear all resets everything
        CutoutGreedyTracker.recordSectionNeedsFull(9, 4);
        assertEquals(1, CutoutGreedyTracker.totalFullSections());
        long eBeforeClearAll = CutoutGreedyTracker.epoch();
        CutoutGreedyTracker.clearAll();
        assertEquals(0, CutoutGreedyTracker.totalFullSections());
        assertEquals(0, CutoutGreedyTracker.totalUncertainRegions());
        assertFalse(CutoutGreedyTracker.isRegionClean(9));
        assertTrue(CutoutGreedyTracker.epoch() > eBeforeClearAll);
    }

    @Test
    void vertexScannerDetectsAllGreedyAlphasCustomAlphasAndMalformedBuffers() {
        // Empty mesh -> CLEAN
        assertEquals(CutoutMeshScanAccess.STATE_CLEAN,
            CutoutGreedyTracker.scanVertexBytes(new byte[0], new int[0]));
        assertEquals(CutoutMeshScanAccess.STATE_CLEAN,
            CutoutGreedyTracker.scanVertexBuffer(0L, 0, new int[0]));

        // 4 opaque vertices (alpha = 255) with 14-int paired segments [count, facing, ...]
        byte[] cleanVerts = makeCompactVertices(255, 255, 255, 255);
        int[] pairedSegs = new int[] { 4, 0, 0, 1, 0, 2, 0, 3, 0, 4, 0, 5, 0, 6 };
        assertEquals(CutoutMeshScanAccess.STATE_CLEAN,
            CutoutGreedyTracker.scanVertexBytes(cleanVerts, pairedSegs));

        // 7-int flat segments layout
        int[] flatSegs = new int[] { 4, 0, 0, 0, 0, 0, 0 };
        assertEquals(CutoutMeshScanAccess.STATE_CLEAN,
            CutoutGreedyTracker.scanVertexBytes(cleanVerts, flatSegs));

        // Every greedy alpha value [234..251] MUST trigger NEEDS_FULL (zero false negatives)
        for (int alpha = 234; alpha <= 251; alpha++) {
            byte[] greedy = makeCompactVertices(255, 255, alpha, 255);
            assertEquals(CutoutMeshScanAccess.STATE_NEEDS_FULL,
                CutoutGreedyTracker.scanVertexBytes(greedy, pairedSegs),
                "Greedy alpha " + alpha + " must force full CUTOUT pipeline");
        }

        // Non-opaque custom vertex alphas outside [234..251] MUST ALSO trigger NEEDS_FULL
        // so slim vec3 v_Color narrowing is 100% bit-identical
        for (int alpha : new int[] { 0, 1, 127, 128, 233, 252, 253, 254 }) {
            byte[] tinted = makeCompactVertices(255, alpha, 255, 255);
            assertEquals(CutoutMeshScanAccess.STATE_NEEDS_FULL,
                CutoutGreedyTracker.scanVertexBytes(tinted, pairedSegs),
                "Non-opaque vertex alpha " + alpha + " must force full CUTOUT pipeline");
        }

        // Malformed lengths / segment mismatches / null data MUST fail safe to NEEDS_FULL
        assertEquals(CutoutMeshScanAccess.STATE_NEEDS_FULL,
            CutoutGreedyTracker.scanVertexBytes(null, pairedSegs));
        assertEquals(CutoutMeshScanAccess.STATE_NEEDS_FULL,
            CutoutGreedyTracker.scanVertexBytes(new byte[19], null));
        assertEquals(CutoutMeshScanAccess.STATE_NEEDS_FULL,
            CutoutGreedyTracker.scanVertexBytes(cleanVerts, new int[] { 8, 0 }));
        assertEquals(CutoutMeshScanAccess.STATE_NEEDS_FULL,
            CutoutGreedyTracker.scanVertexBuffer(0L, 20, pairedSegs));

        // Off-heap direct scan via MemoryUtil
        ByteBuffer cleanDirect = MemoryUtil.memAlloc(cleanVerts.length);
        ByteBuffer greedyDirect = MemoryUtil.memAlloc(cleanVerts.length);
        try {
            cleanDirect.put(cleanVerts).flip();
            byte[] greedyVerts = makeCompactVertices(255, 255, 240, 255);
            greedyDirect.put(greedyVerts).flip();

            assertEquals(CutoutMeshScanAccess.STATE_CLEAN,
                CutoutGreedyTracker.scanVertexBuffer(MemoryUtil.memAddress(cleanDirect), cleanVerts.length, pairedSegs));
            assertEquals(CutoutMeshScanAccess.STATE_NEEDS_FULL,
                CutoutGreedyTracker.scanVertexBuffer(MemoryUtil.memAddress(greedyDirect), greedyVerts.length, pairedSegs));
        } finally {
            MemoryUtil.memFree(cleanDirect);
            MemoryUtil.memFree(greedyDirect);
        }
    }

    @Test
    void preparedPassDrawsCachesAndInvalidatesOnCutoutEpoch() {
        PreparedPassDraws draws = new PreparedPassDraws();
        Object token = new Object();
        long e1 = CutoutGreedyTracker.epoch();

        draws.beginRebuild();
        draws.appendEntry(null, null, null, null, 0, 0, 0, 100L, 1, true);
        draws.appendEntry(null, null, null, null, 16, 0, 0, 100L, 2, true);
        draws.finishRebuild(token, 1L, 1L, e1, false);

        assertTrue(draws.isValidFor(token, 1L, 1L, e1, false));
        assertTrue(draws.allCleanCutout());
        assertFalse(draws.noneCleanCutout());
        assertEquals(2, draws.cleanCutoutCount());

        // Bumping CutoutGreedyTracker epoch invalidates PreparedPassDraws immediately
        CutoutGreedyTracker.recordSectionNeedsFull(2, 5);
        long e2 = CutoutGreedyTracker.epoch();
        assertFalse(draws.isValidFor(token, 1L, 1L, e2, false),
            "PreparedPassDraws must invalidate when CutoutGreedyTracker.epoch() advances");

        draws.beginRebuild();
        draws.appendEntry(null, null, null, null, 0, 0, 0, 100L, 1, true);
        draws.appendEntry(null, null, null, null, 16, 0, 0, 100L, 2, false);
        draws.finishRebuild(token, 1L, 1L, e2, false);

        assertTrue(draws.isValidFor(token, 1L, 1L, e2, false));
        assertFalse(draws.allCleanCutout());
        assertFalse(draws.noneCleanCutout());
        assertEquals(1, draws.cleanCutoutCount());
        assertTrue(draws.isCleanCutoutAt(0));
        assertFalse(draws.isCleanCutoutAt(1));
    }

    @Test
    void slimCutoutCompanionPipelinesInteractCleanlyWithNoFadeAndEvict() {
        BorealiumShaderOptimizer.setSgVulkaniteForTesting(true);
        BorealiumShaderOptimizer.setSgVulkaniteFadeActiveForTesting(true);
        BorealiumShaderOptimizer.setGreedyMeshingForTesting(true);

        RenderPipeline baseCutout = buildStubCutoutPipeline(
            "terrain_cutout_greedy_bayer",
            BorealiumShaderOptimizer.DEFINE_V3,
            BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED,
            BorealiumShaderOptimizer.DEFINE_FADE_BAYER,
            BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST,
            BorealiumShaderOptimizer.DEFINE_FOG_PER_VERTEX,
            BorealiumShaderOptimizer.DEFINE_REGION_TABLE_UBO
        );

        // 1. Fading non-greedy CUTOUT companion keeps FADE_BAYER while stripping GREEDY_UNIFIED
        RenderPipeline slimFading = BorealiumShaderOptimizer.getOrCreateSlimCutoutPipeline(baseCutout, false);
        assertNotNull(slimFading);
        assertSame(slimFading, BorealiumShaderOptimizer.getOrCreateSlimCutoutPipeline(baseCutout, false),
            "Slim fading CUTOUT pipeline must be cached");
        assertTrue(BorealiumShaderOptimizer.isSlimCutoutPipeline(slimFading));
        assertFalse(BorealiumShaderOptimizer.isNoFadePipeline(slimFading));
        ShaderDefines fadingDefs = slimFading.getShaderDefines();
        assertTrue(fadingDefs.flags().contains(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY));
        assertTrue(fadingDefs.flags().contains(BorealiumShaderOptimizer.DEFINE_CUTOUT_RGB_COLOR));
        assertTrue(fadingDefs.flags().contains(BorealiumShaderOptimizer.DEFINE_FADE_BAYER));
        assertTrue(fadingDefs.flags().contains(BorealiumShaderOptimizer.DEFINE_REGION_TABLE_UBO));
        assertFalse(fadingDefs.flags().contains(BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED));
        assertEquals("0.5", fadingDefs.values().get("ALPHA_CUTOUT"));
        assertEquals("7", fadingDefs.values().get("CUSTOM_KEY"));

        // 2. Settled non-greedy CUTOUT companion gets BOTH wins: VANILLA_ONLY + CUTOUT_RGB_COLOR + FADE_NONE!
        RenderPipeline slimSettled = BorealiumShaderOptimizer.getOrCreateSlimCutoutPipeline(baseCutout, true);
        assertNotNull(slimSettled);
        assertNotSame(slimFading, slimSettled);
        assertSame(slimSettled, BorealiumShaderOptimizer.getOrCreateSlimCutoutPipeline(baseCutout, true),
            "Slim settled CUTOUT pipeline must be cached");
        assertTrue(BorealiumShaderOptimizer.isSlimCutoutPipeline(slimSettled));
        assertTrue(BorealiumShaderOptimizer.isNoFadePipeline(slimSettled),
            "Settled slim CUTOUT must combine NO_FADE + slim non-greedy in one pipeline");
        ShaderDefines settledDefs = slimSettled.getShaderDefines();
        assertTrue(settledDefs.flags().contains(BorealiumShaderOptimizer.DEFINE_FADE_NONE));
        assertTrue(settledDefs.flags().contains(BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY));
        assertTrue(settledDefs.flags().contains(BorealiumShaderOptimizer.DEFINE_CUTOUT_RGB_COLOR));
        assertFalse(settledDefs.flags().contains(BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED));
        assertFalse(settledDefs.flags().contains(BorealiumShaderOptimizer.DEFINE_FADE_BAYER));
        assertFalse(settledDefs.flags().contains(BorealiumShaderOptimizer.DEFINE_FADE_FOG));
        assertEquals("0.5", settledDefs.values().get("ALPHA_CUTOUT"));
        assertTrue(slimSettled.getLocation().getPath().endsWith("_borealium_slim_cutout_nofade"));

        // Already-maximally-slim returns null on buildSlimCutoutVariant
        assertNull(BorealiumShaderOptimizer.buildSlimCutoutVariant(slimSettled, true));
        assertNull(BorealiumShaderOptimizer.buildSlimCutoutVariant(slimFading, false));

        // Defense in depth: SOLID (no ALPHA_CUTOUT) and OIT pipelines are rejected
        Identifier terrainId = Identifier.parse(BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER);
        RenderPipeline solidPipe = RenderPipeline.builder()
            .withLocation(Identifier.fromNamespaceAndPath("sodium", "terrain_solid"))
            .withVertexShader(terrainId)
            .withFragmentShader(terrainId)
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
            .withVertexBinding(0, DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP)
            .withShaderDefine(BorealiumShaderOptimizer.DEFINE_V3)
            .withShaderDefine(BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED)
            .build();
        assertNull(BorealiumShaderOptimizer.buildSlimCutoutVariant(solidPipe, true));

        RenderPipeline oitCutout = RenderPipeline.builder()
            .withLocation(Identifier.fromNamespaceAndPath("sodium", "terrain_cutout_oit"))
            .withVertexShader(terrainId)
            .withFragmentShader(terrainId)
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
            .withVertexBinding(0, DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP)
            .withShaderDefine("ALPHA_CUTOUT", 0.5f)
            .withShaderDefine("OIT")
            .withShaderDefine("OIT_ACCUMULATE")
            .withShaderDefine(BorealiumShaderOptimizer.DEFINE_V3)
            .build();
        assertNull(BorealiumShaderOptimizer.buildSlimCutoutVariant(oitCutout, true));

        // Eviction clears cached slim pipelines
        assertEquals(2, BorealiumShaderOptimizer.cachedSlimCutoutPipelineCountForTesting());
        BorealiumShaderOptimizer.clearNoFadePipelines();
        assertEquals(0, BorealiumShaderOptimizer.cachedSlimCutoutPipelineCountForTesting());
        RenderPipeline rebuilt = BorealiumShaderOptimizer.getOrCreateSlimCutoutPipeline(baseCutout, true);
        assertNotNull(rebuilt);
        assertNotSame(slimSettled, rebuilt);
    }

    @Test
    void slimCutoutShadersStripGreedyUnpackNarrowColorVaryingAndValidateWithGlslcSpirvVal() throws Exception {
        BorealiumShaderOptimizer.setGreedyMeshingForTesting(true);
        BorealiumShaderOptimizer.setTerrainFp16ColorIoForTesting(true);
        Shader2Caps.setShaderFloat16ForTesting(true);

        // Start from real Sodium 0.9.4 terrain shaders patched EXACTLY as greedy-meshing-0.6.5+26.3.jar
        // patches them at runtime (injecting v_GreedyFaceId / v_BlockPos!).
        String greedyVsh = applyGreedyMeshingVshPatch(
            readClasspathText("/assets/sodium/shaders/blocks/block_layer_opaque.vsh"));
        String greedyFsh = applyGreedyMeshingFshPatch(
            readClasspathText("/assets/sodium/shaders/blocks/block_layer_opaque.fsh"));
        assertTrue(greedyVsh.contains("v_GreedyFaceId"), "Test fixture must contain greedy_meshing VS patch");
        assertTrue(greedyFsh.contains("v_GreedyFaceId"), "Test fixture must contain greedy_meshing FS patch");

        // 1. Greedy CUTOUT baseline (current behavior with greedy_meshing installed)
        ShaderDefines greedyDefs = cutoutDefines(
            BorealiumShaderOptimizer.DEFINE_FADE_BAYER,
            BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED,
            false,
            false
        );
        CompiledStagePair greedySpv = compileAndDisassemble("cutout_greedy", greedyVsh, greedyFsh, greedyDefs, true);

        // 1b. Greedy CUTOUT settled (FADE_NONE, apples-to-apples vs slim_settled)
        ShaderDefines greedySettledDefs = cutoutDefines(
            BorealiumShaderOptimizer.DEFINE_FADE_NONE,
            BorealiumShaderOptimizer.DEFINE_GREEDY_UNIFIED,
            false,
            false
        );
        CompiledStagePair greedySettledSpv = compileAndDisassemble("cutout_greedy_settled", greedyVsh, greedyFsh, greedySettledDefs, true);

        // 2. Slim non-greedy FADING CUTOUT (strips greedy + vec3 v_Color, keeps FADE_BAYER)
        ShaderDefines slimFadingDefs = cutoutDefines(
            BorealiumShaderOptimizer.DEFINE_FADE_BAYER,
            BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY,
            true,
            false
        );
        CompiledStagePair slimFadingSpv = compileAndDisassemble("cutout_slim_fading", greedyVsh, greedyFsh, slimFadingDefs, true);

        // 3. Slim non-greedy SETTLED CUTOUT (strips greedy + FADE_NONE + vec3 v_Color — maximum win!)
        ShaderDefines slimSettledDefs = cutoutDefines(
            BorealiumShaderOptimizer.DEFINE_FADE_NONE,
            BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY,
            true,
            false
        );
        CompiledStagePair slimSettledSpv = compileAndDisassemble("cutout_slim_settled", greedyVsh, greedyFsh, slimSettledDefs, true);

        // 4. Slim non-greedy SETTLED CUTOUT on non-FP16 fallback path (standard FS_V3_STANDARD_MAIN)
        BorealiumShaderOptimizer.setTerrainFp16ColorIoForTesting(false);
        CompiledStagePair slimFallbackSpv = compileAndDisassemble("cutout_slim_fallback", greedyVsh, greedyFsh, slimSettledDefs, false);
        BorealiumShaderOptimizer.setTerrainFp16ColorIoForTesting(true);

        // 5. OIT CUTOUT (must keep vec4 v_Color and remain unaffected)
        ShaderDefines oitDefs = cutoutDefines(
            BorealiumShaderOptimizer.DEFINE_FADE_NONE,
            BorealiumShaderOptimizer.DEFINE_VANILLA_ONLY,
            true,
            true
        );
        CompiledStagePair oitSpv = compileAndDisassemble("cutout_oit", greedyVsh, greedyFsh, oitDefs, true);

        // Verify greedy baseline STILL compiles greedy unpack (2 texture samples, v_PackedOrigin, v4float v_Color)
        assertTrue(greedySpv.fsDis.contains("\"v_PackedOrigin\""), "Greedy CUTOUT baseline must keep v_PackedOrigin");
        assertTrue(greedySpv.fsDis.contains("\"v_PackedMeta\""), "Greedy CUTOUT baseline must keep v_PackedMeta");
        assertTrue(countRegex(SPIRV_TEX_SAMPLE, greedySpv.fsDis) >= 2,
            "Greedy CUTOUT baseline should have >=2 OpImageSample* (textureGrad + texture)");
        assertTrue(isVaryingType(greedySpv.fsDis, "v_Color", "%_ptr_Input_v4float"),
            "Greedy CUTOUT baseline must keep vec4 v_Color");

        // Verify SLIM FADING CUTOUT strips greedy completely and narrows v_Color to mediump vec3
        assertFalse(slimFadingSpv.vsDis.contains("\"v_PackedOrigin\""), "Slim fading VS must drop v_PackedOrigin");
        assertFalse(slimFadingSpv.fsDis.contains("\"v_PackedOrigin\""), "Slim fading FS must drop v_PackedOrigin");
        assertTrue(slimFadingSpv.fsDis.contains("\"v_PackedMeta\""), "Slim fading FS must keep v_PackedMeta for Bayer fade");
        assertEquals(0, countMatches(slimFadingSpv.fsDis, "OpDPdx") + countMatches(slimFadingSpv.fsDis, "OpDPdy"),
            "Slim fading FS must have zero OpDPdx/OpDPdy");
        assertEquals(1, countRegex(SPIRV_TEX_SAMPLE, slimFadingSpv.fsDis),
            "Slim fading FS must have exactly 1 OpImageSample*");
        assertTrue(isVaryingType(slimFadingSpv.vsDis, "v_Color", "%_ptr_Output_v3float"),
            "Slim fading VS must output vec3 v_Color");
        assertTrue(isVaryingType(slimFadingSpv.fsDis, "v_Color", "%_ptr_Input_v3float"),
            "Slim fading FS must input vec3 v_Color");
        assertTrue(hasVarDecoration(slimFadingSpv.fsDis, "v_Color", "RelaxedPrecision"),
            "Slim fading FS v_Color must keep RelaxedPrecision (mediump)");

        // Verify SLIM SETTLED CUTOUT strips BOTH greedy AND fade!
        assertFalse(slimSettledSpv.vsDis.contains("\"v_PackedOrigin\""), "Slim settled VS must drop v_PackedOrigin");
        assertFalse(slimSettledSpv.fsDis.contains("\"v_PackedOrigin\""), "Slim settled FS must drop v_PackedOrigin");
        assertFalse(slimSettledSpv.vsDis.contains("\"v_PackedMeta\""), "Slim settled VS must drop v_PackedMeta");
        assertFalse(slimSettledSpv.fsDis.contains("\"v_PackedMeta\""), "Slim settled FS must drop v_PackedMeta");
        assertFalse(slimSettledSpv.vsDis.contains("OpImageFetch"), "Slim settled VS must drop u_SectionTimeInfo texelFetch");
        assertEquals(0, countMatches(slimSettledSpv.fsDis, "OpDPdx") + countMatches(slimSettledSpv.fsDis, "OpDPdy"),
            "Slim settled FS must have zero OpDPdx/OpDPdy");
        assertEquals(1, countRegex(SPIRV_TEX_SAMPLE, slimSettledSpv.fsDis),
            "Slim settled FS must have exactly 1 OpImageSample*");
        assertTrue(isVaryingType(slimSettledSpv.vsDis, "v_Color", "%_ptr_Output_v3float"),
            "Slim settled VS must output vec3 v_Color");
        assertTrue(isVaryingType(slimSettledSpv.fsDis, "v_Color", "%_ptr_Input_v3float"),
            "Slim settled FS must input vec3 v_Color");
        assertTrue(hasVarDecoration(slimSettledSpv.fsDis, "v_Color", "RelaxedPrecision"),
            "Slim settled FS v_Color must keep RelaxedPrecision (mediump)");
        assertTrue(slimSettledSpv.fsDis.contains("OpCapability Float16"),
            "Slim settled FS must retain explicit Float16 texture/lighting path");

        // Verify non-FP16 fallback path ALSO compiles with vec3 v_Color and 1 texture sample
        assertTrue(isVaryingType(slimFallbackSpv.fsDis, "v_Color", "%_ptr_Input_v3float"),
            "Non-FP16 slim settled FS must also use vec3 v_Color");
        assertEquals(1, countRegex(SPIRV_TEX_SAMPLE, slimFallbackSpv.fsDis));

        // Verify OIT CUTOUT retains vec4 v_Color even if DEFINE_CUTOUT_RGB_COLOR were accidentally passed
        assertTrue(isVaryingType(oitSpv.vsDis, "v_Color", "%_ptr_Output_v4float"),
            "OIT CUTOUT VS must keep vec4 v_Color");
        assertTrue(isVaryingType(oitSpv.fsDis, "v_Color", "%_ptr_Input_v4float"),
            "OIT CUTOUT FS must keep vec4 v_Color");

        // Measure SPIR-V ALU & total instruction reduction (greedy vs slim fading vs slim settled)
        int greedyAlu = countRegex(SPIRV_ALU_INSTR, greedySpv.fsDis);
        int greedySettledAlu = countRegex(SPIRV_ALU_INSTR, greedySettledSpv.fsDis);
        int slimFadingAlu = countRegex(SPIRV_ALU_INSTR, slimFadingSpv.fsDis);
        int slimSettledAlu = countRegex(SPIRV_ALU_INSTR, slimSettledSpv.fsDis);
        int greedyLines = countBodyInstructions(greedySpv.fsDis);
        int greedySettledLines = countBodyInstructions(greedySettledSpv.fsDis);
        int slimFadingLines = countBodyInstructions(slimFadingSpv.fsDis);
        int slimSettledLines = countBodyInstructions(slimSettledSpv.fsDis);

        System.out.printf(
            "[Wave9B-1 SPIR-V CUTOUT FS] greedy(bayer): %d instrs / %d alu / %d tex | greedy(nofade): %d instrs / %d alu / %d tex -> slim_fading: %d instrs / %d alu / %d tex -> slim_settled: %d instrs / %d alu / %d tex%n",
            greedyLines, greedyAlu, countRegex(SPIRV_TEX_SAMPLE, greedySpv.fsDis),
            greedySettledLines, greedySettledAlu, countRegex(SPIRV_TEX_SAMPLE, greedySettledSpv.fsDis),
            slimFadingLines, slimFadingAlu, countRegex(SPIRV_TEX_SAMPLE, slimFadingSpv.fsDis),
            slimSettledLines, slimSettledAlu, countRegex(SPIRV_TEX_SAMPLE, slimSettledSpv.fsDis)
        );

        assertTrue(slimFadingAlu * 10 <= greedyAlu * 6,
            "Slim fading CUTOUT FS ALU (" + slimFadingAlu + ") must drop >=40% vs greedy(bayer) (" + greedyAlu + ")");
        assertTrue(slimSettledAlu * 2 <= greedySettledAlu,
            "Slim settled CUTOUT FS ALU (" + slimSettledAlu + ") must drop >=50% vs greedy(nofade) (" + greedySettledAlu + ")");
        assertTrue(slimSettledAlu < slimFadingAlu,
            "Slim settled CUTOUT FS ALU (" + slimSettledAlu + ") must be strictly below slim fading (" + slimFadingAlu + ")");
        assertTrue(slimSettledLines * 2 < greedyLines,
            "Slim settled CUTOUT FS body instrs (" + slimSettledLines + ") must drop >50% vs greedy(bayer) (" + greedyLines + ")");
    }

    private CompiledStagePair compileAndDisassemble(
        String label,
        String rawVsh,
        String rawFsh,
        ShaderDefines defines,
        boolean applyFp16
    ) throws Exception {
        String vsh = BorealiumShaderTransformer.transform(
            BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, rawVsh, ShaderType.VERTEX, defines
        );
        String fsh = BorealiumShaderTransformer.transform(
            BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, rawFsh, ShaderType.FRAGMENT, defines
        );
        if (applyFp16) {
            fsh = TerrainFp16Optimizer.transform(
                BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER, ShaderType.FRAGMENT, fsh, defines
            );
        }

        Path vshPath = tempDir.resolve(label + ".vert");
        Path fshPath = tempDir.resolve(label + ".frag");
        Path vsSpv = tempDir.resolve(label + ".vert.spv");
        Path fsSpv = tempDir.resolve(label + ".frag.spv");
        Files.writeString(vshPath, resolveIncludes(vsh), StandardCharsets.UTF_8);
        Files.writeString(fshPath, resolveIncludes(fsh), StandardCharsets.UTF_8);

        runCmd(buildGlslcCmd(defines, vshPath, vsSpv));
        runCmd(buildGlslcCmd(defines, fshPath, fsSpv));
        runCmd(List.of("spirv-val", "--target-env", "vulkan1.2", vsSpv.toString()));
        runCmd(List.of("spirv-val", "--target-env", "vulkan1.2", fsSpv.toString()));

        String vsDis = runCmd(List.of("spirv-dis", vsSpv.toString()));
        String fsDis = runCmd(List.of("spirv-dis", fsSpv.toString()));
        return new CompiledStagePair(vsDis, fsDis);
    }

    private record CompiledStagePair(String vsDis, String fsDis) {}

    private static byte[] makeCompactVertices(int... alphas) {
        byte[] data = new byte[alphas.length * CutoutGreedyTracker.COMPACT_VERTEX_STRIDE];
        for (int i = 0; i < alphas.length; i++) {
            int base = i * CutoutGreedyTracker.COMPACT_VERTEX_STRIDE;
            // Little-endian ABGR at +8..+11: RGB=0xFF, alpha at +11
            data[base + 8] = (byte) 0xFF;
            data[base + 9] = (byte) 0xFF;
            data[base + 10] = (byte) 0xFF;
            data[base + 11] = (byte) (alphas[i] & 0xFF);
        }
        return data;
    }

    private static RenderPipeline buildStubCutoutPipeline(String path, String... flags) {
        Identifier terrainId = Identifier.parse(BorealiumShaderTransformer.SODIUM_TERRAIN_SHADER);
        RenderPipeline.Builder b = RenderPipeline.builder()
            .withLocation(Identifier.fromNamespaceAndPath("sodium", path))
            .withVertexShader(terrainId)
            .withFragmentShader(terrainId)
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
            .withVertexBinding(0, DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP)
            .withShaderDefine("ALPHA_CUTOUT", 0.5f)
            .withShaderDefine("CUSTOM_KEY", 7);
        for (String flag : flags) {
            b.withShaderDefine(flag);
        }
        return b.build();
    }

    private static ShaderDefines cutoutDefines(String fade, String greedy, boolean rgbColor, boolean oit) {
        ShaderDefines.Builder b = ShaderDefines.builder()
            .define("USE_VERTEX_COMPRESSION")
            .define("USE_FOG")
            .define("ALPHA_CUTOUT", "0.5")
            .define(BorealiumShaderOptimizer.DEFINE_V3)
            .define(fade)
            .define(BorealiumShaderOptimizer.DEFINE_SAMPLING_HW_FAST)
            .define(BorealiumShaderOptimizer.DEFINE_FOG_PER_VERTEX)
            .define(greedy);
        if (rgbColor) {
            b.define(BorealiumShaderOptimizer.DEFINE_CUTOUT_RGB_COLOR);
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

    private static String applyGreedyMeshingVshPatch(String rawVsh) {
        return rawVsh.replace(
            "void main() {",
            "layout(location = 4) out vec3 v_BlockPos;\nlayout(location = 5) flat out int v_GreedyFaceId;\n\nvoid main() {\n"
                + "    int _gm_id = int(round(_vert_color.a * 255.0));\n"
                + "    v_BlockPos = _vert_position;\n"
                + "    v_GreedyFaceId = _gm_id;"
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
                "layout(location = 4) in vec3 v_BlockPos;\nlayout(location = 5) flat in int v_GreedyFaceId;\n\nvoid main() {\n"
                    + "    // ---- Greedy Meshing UV tiling ----\n"
                    + "    int _gm_faceId = v_GreedyFaceId;\n"
                    + "    bool _gm_isGreedy = _gm_faceId >= 234 && _gm_faceId <= 251;\n"
                    + "    vec4 _gm_VertexColor = v_Color;\n"
                    + "    if (_gm_isGreedy) _gm_VertexColor.a = 1.0;\n"
                    + "    vec2 _gm_TexCoord = v_TexCoord;\n"
                    + "    vec2 _gm_du = vec2(0.0);\n"
                    + "    vec2 _gm_dv = vec2(0.0);\n"
                    + "    vec2 _gm_texelScreenSize = vec2(0.0);\n"
                    + "    if (_gm_isGreedy) {\n"
                    + "        int _gm_spritePixels;\n"
                    + "        int _gm_face;\n"
                    + "        if (_gm_faceId <= 239) { _gm_spritePixels = 64; _gm_face = _gm_faceId - 234; }\n"
                    + "        else if (_gm_faceId <= 245) { _gm_spritePixels = 32; _gm_face = _gm_faceId - 240; }\n"
                    + "        else { _gm_spritePixels = 16; _gm_face = _gm_faceId - 246; }\n"
                    + "        vec2 _gm_pixelSize = 1.0 / vec2(textureSize(u_BlockTex, 0));\n"
                    + "        vec2 _gm_spriteSize = float(_gm_spritePixels) * _gm_pixelSize;\n"
                    + "        vec2 _gm_spriteOrigin = v_TexCoord - _gm_spriteSize * 0.5;\n"
                    + "        vec2 _gm_local;\n"
                    + "        if      (_gm_face == 0) _gm_local = vec2(fract(v_BlockPos.x), 1.0 - fract(v_BlockPos.z));\n"
                    + "        else if (_gm_face == 1) _gm_local = fract(v_BlockPos.xz);\n"
                    + "        else if (_gm_face == 2) _gm_local = vec2(1.0 - fract(v_BlockPos.x), 1.0 - fract(v_BlockPos.y));\n"
                    + "        else if (_gm_face == 3) _gm_local = vec2(fract(v_BlockPos.x), 1.0 - fract(v_BlockPos.y));\n"
                    + "        else if (_gm_face == 4) _gm_local = vec2(fract(v_BlockPos.z), 1.0 - fract(v_BlockPos.y));\n"
                    + "        else                    _gm_local = vec2(1.0 - fract(v_BlockPos.z), 1.0 - fract(v_BlockPos.y));\n"
                    + "        vec2 _gm_uv = _gm_spriteOrigin + _gm_local * _gm_spriteSize;\n"
                    + "        vec2 _gm_halfTexel = _gm_pixelSize * 0.5;\n"
                    + "        _gm_TexCoord = clamp(_gm_uv, _gm_spriteOrigin + _gm_halfTexel, _gm_spriteOrigin + _gm_spriteSize - _gm_halfTexel);\n"
                    + "        if (_gm_face <= 1) { _gm_du = dFdx(v_BlockPos.xz) * _gm_spriteSize; _gm_dv = dFdy(v_BlockPos.xz) * _gm_spriteSize; }\n"
                    + "        else if (_gm_face <= 3) { _gm_du = dFdx(v_BlockPos.xy) * _gm_spriteSize; _gm_dv = dFdy(v_BlockPos.xy) * _gm_spriteSize; }\n"
                    + "        else { _gm_du = dFdx(v_BlockPos.zy) * _gm_spriteSize; _gm_dv = dFdy(v_BlockPos.zy) * _gm_spriteSize; }\n"
                    + "        _gm_texelScreenSize = sqrt(_gm_du * _gm_du + _gm_dv * _gm_dv);\n"
                    + "    }\n"
                    + "    // ---- End Greedy Meshing ----\n"
            )
            .replace(
                "vec4 color = u_UseRGSS ? sampleRGSS(u_BlockTex, _gm_TexCoord, u_TexelSize) : sampleNearest(u_BlockTex, _gm_TexCoord, u_TexelSize);",
                "vec4 color = _gm_isGreedy ? sampleNearest(u_BlockTex, _gm_TexCoord, u_TexelSize, _gm_du, _gm_dv, _gm_texelScreenSize) : (u_UseRGSS ? sampleRGSS(u_BlockTex, _gm_TexCoord, u_TexelSize) : sampleNearest(u_BlockTex, _gm_TexCoord, u_TexelSize));"
            );
    }

    private static boolean isVaryingType(String spirvDis, String varName, String ptrTypeName) {
        Pattern namePattern = Pattern.compile("OpName (%\\S+) \"" + Pattern.quote(varName) + "\"");
        Matcher m = namePattern.matcher(spirvDis);
        while (m.find()) {
            String id = m.group(1);
            if (spirvDis.contains(id + " = OpVariable " + ptrTypeName + " ")) {
                return true;
            }
        }
        return false;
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

    private static int countBodyInstructions(String spirvDis) {
        int start = spirvDis.indexOf("OpFunction ");
        if (start < 0) {
            return 0;
        }
        return (int) spirvDis.substring(start).lines()
            .map(String::trim)
            .filter(l -> !l.isEmpty() && !l.startsWith(";"))
            .count();
    }

    private static int countRegex(Pattern pattern, String text) {
        Matcher m = pattern.matcher(text);
        int count = 0;
        while (m.find()) {
            count++;
        }
        return count;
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
        try (InputStream is = Wave9bCutoutSlimTest.class.getResourceAsStream(resource)) {
            assertNotNull(is, "Missing classpath resource: " + resource);
            return new String(is.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        }
    }
}
