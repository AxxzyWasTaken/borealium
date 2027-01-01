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
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.resources.Identifier;
import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.compat.ModCompatMatrix;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for Wave 2F1 capabilities, Honeykrisp explicit-depth bug fix, Iris + Vitrail
 * shader-pack deferral, vanilla resource-pack hash protection, paired VS+FS lockstep guard,
 * master toggle behavior, and persistent SPIR-V disk cache.
 */
final class Shader2CapsAndCompatTest {
    private static final Path MC_JAR = Path.of("/tmp/borealium-ref/pack/mc-26.3.jar");

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
        BorealiumMetrics.INSTANCE.setIrisShaderPackActive(false);
        ModCompatMatrix.setInstanceForTesting(null);
        Shader2Caps.resetForTesting();
        ShaderPackCompatGuard.resetForTesting();
        SpirvDiskCache.resetDefaultForTesting();
    }

    @AfterEach
    void tearDown() {
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
        BorealiumMetrics.INSTANCE.setIrisShaderPackActive(false);
        ModCompatMatrix.setInstanceForTesting(null);
        Shader2Caps.resetForTesting();
        ShaderPackCompatGuard.resetForTesting();
        SpirvDiskCache.resetDefaultForTesting();
    }

    @Test
    void honeykrispExplicitDepthBugFixedOnLinuxAndPreservedOnMacOs() {
        // Linux Mesa Honeykrisp ("Apple M4 Max (G16C B1)") MUST suppress false explicitDepthRequired
        assertTrue(Shader2Caps.shouldSuppressExplicitDepth(
            "Linux", "Apple M4 Max (G16C B1)", "Mesa 26.1.0-devel", Shader2Caps.VENDOR_ID_APPLE
        ));
        assertTrue(Shader2Caps.shouldSuppressExplicitDepth(
            "Linux", "Apple M4 Max (G16C B1)", null, 0
        ));
        assertTrue(Shader2Caps.shouldSuppressExplicitDepth(
            "Linux", "Unknown GPU", "Mesa Honeykrisp", 0
        ));

        // macOS MoltenVK MUST NEVER suppress explicitDepthRequired
        assertFalse(Shader2Caps.shouldSuppressExplicitDepth(
            "Mac OS X", "Apple M4 Max", "MoltenVK 1.2.10", Shader2Caps.VENDOR_ID_APPLE
        ));
        assertFalse(Shader2Caps.shouldSuppressExplicitDepth(
            "Darwin", "Apple M4 Max", "MoltenVK", Shader2Caps.VENDOR_ID_APPLE
        ));

        // Non-Apple non-Mesa Linux GPU is unaffected
        assertFalse(Shader2Caps.shouldSuppressExplicitDepth(
            "Linux", "NVIDIA GeForce RTX 4090", "NVIDIA 570.0", 0x10DE
        ));

        // Toggling Borealium off cleanly disables suppression
        BorealiumServices.setConfig(disabledConfig());
        assertFalse(Shader2Caps.shouldSuppressExplicitDepth(
            "Linux", "Apple M4 Max (G16C B1)", "Mesa 26.1.0-devel", Shader2Caps.VENDOR_ID_APPLE
        ));
    }

    @Test
    void shaderFloat16FeatureSetResolvesVulkan12StructOffset() {
        FeatureSet fs = Shader2Caps.shaderFloat16FeatureSet();
        assertNotNull(fs);
        assertEquals("Borealium Shader Float16", fs.name());
        assertEquals(1, fs.features().size());
        var feature = fs.features().iterator().next();
        assertEquals("shaderFloat16", feature.name());
        assertTrue(feature.offset() > 0, "Expected valid non-zero offset in VkPhysicalDeviceVulkan12Features");
    }

    @Test
    void irisAndVitrailGuardsBypassAllGlslTransforms() throws Exception {
        String rawComposite = readJarShader("assets/minecraft/shaders/core/oit_composite.fsh");
        String rawAddInc = readJarShader("assets/minecraft/shaders/include/oit_add_transmittance.glsl");
        String rawGlint = readJarShader("assets/minecraft/shaders/core/glint.fsh");
        String rawGui = readJarShader("assets/minecraft/shaders/core/gui.fsh");

        Shader2Caps.setShaderFloat16ForTesting(true);

        // Baseline: neither Iris nor Vitrail active -> transforms execute for OIT/world shaders;
        // GUI/HUD/text shaders remain strictly untouched FP32 on Honeykrisp.
        ShaderPackCompatGuard.setProbeForTesting(probe(false, false, false, false));
        assertFalse(ShaderPackCompatGuard.isExternalShaderPackActive());
        assertNotEquals(rawComposite, Shader2PipelineCoordinator.transformShader(
            OitShaderOptimizer.SHADER_OIT_COMPOSITE, rawComposite, ShaderType.FRAGMENT, ShaderDefines.EMPTY
        ));
        assertNotEquals(rawAddInc, Shader2PipelineCoordinator.transformIncludeSource(
            OitShaderOptimizer.INCLUDE_OIT_ADD_TRANSMITTANCE, rawAddInc
        ));
        assertNotEquals(rawGlint, Shader2PipelineCoordinator.transformShader(
            NonTerrainShaderOptimizer.SHADER_GLINT, rawGlint, ShaderType.FRAGMENT, ShaderDefines.EMPTY
        ));
        assertEquals(rawGui, Shader2PipelineCoordinator.transformShader(
            NonTerrainShaderOptimizer.SHADER_GUI, rawGui, ShaderType.FRAGMENT, ShaderDefines.EMPTY
        ));

        // Iris active -> ALL GLSL transforms bypassed
        ShaderPackCompatGuard.setProbeForTesting(probe(true, true, false, false));
        assertTrue(ShaderPackCompatGuard.isExternalShaderPackActive());
        assertEquals(rawComposite, Shader2PipelineCoordinator.transformShader(
            OitShaderOptimizer.SHADER_OIT_COMPOSITE, rawComposite, ShaderType.FRAGMENT, ShaderDefines.EMPTY
        ));
        assertEquals(rawAddInc, Shader2PipelineCoordinator.transformIncludeSource(
            OitShaderOptimizer.INCLUDE_OIT_ADD_TRANSMITTANCE, rawAddInc
        ));
        assertEquals(rawGlint, Shader2PipelineCoordinator.transformShader(
            NonTerrainShaderOptimizer.SHADER_GLINT, rawGlint, ShaderType.FRAGMENT, ShaderDefines.EMPTY
        ));

        // Vitrail active (even with Iris absent) -> ALL GLSL transforms bypassed
        ShaderPackCompatGuard.setProbeForTesting(probe(false, false, true, true));
        assertTrue(ShaderPackCompatGuard.isVitrailActive());
        assertTrue(ShaderPackCompatGuard.isExternalShaderPackActive());
        assertEquals(rawComposite, Shader2PipelineCoordinator.transformShader(
            OitShaderOptimizer.SHADER_OIT_COMPOSITE, rawComposite, ShaderType.FRAGMENT, ShaderDefines.EMPTY
        ));
        assertEquals(rawAddInc, Shader2PipelineCoordinator.transformIncludeSource(
            OitShaderOptimizer.INCLUDE_OIT_ADD_TRANSMITTANCE, rawAddInc
        ));
        assertEquals(rawGlint, Shader2PipelineCoordinator.transformShader(
            NonTerrainShaderOptimizer.SHADER_GLINT, rawGlint, ShaderType.FRAGMENT, ShaderDefines.EMPTY
        ));

        // Vitrail installed but NOT drawing a pack -> transforms allowed
        ShaderPackCompatGuard.setProbeForTesting(probe(false, false, true, false));
        assertFalse(ShaderPackCompatGuard.isVitrailActive());
        assertFalse(ShaderPackCompatGuard.isExternalShaderPackActive());
        assertNotEquals(rawComposite, Shader2PipelineCoordinator.transformShader(
            OitShaderOptimizer.SHADER_OIT_COMPOSITE, rawComposite, ShaderType.FRAGMENT, ShaderDefines.EMPTY
        ));
    }

    @Test
    void customResourcePackShadersAndMismatchedPairsAreBypassed() throws Exception {
        Shader2Caps.setShaderFloat16ForTesting(true);
        ShaderPackCompatGuard.setProbeForTesting(probe(false, false, false, false));

        String rawEntityVsh = readJarShader("assets/minecraft/shaders/core/entity.vsh");
        String rawEntityFsh = readJarShader("assets/minecraft/shaders/core/entity.fsh");
        String modifiedEntityVsh = rawEntityVsh + "\n// custom resource pack override\n";

        // Modified shader itself is bypassed untouched
        assertFalse(VanillaShaderFingerprints.isVanillaShader(
            NonTerrainShaderOptimizer.SHADER_ENTITY, ShaderType.VERTEX, modifiedEntityVsh
        ));
        assertEquals(modifiedEntityVsh, NonTerrainShaderOptimizer.transform(
            NonTerrainShaderOptimizer.SHADER_ENTITY, ShaderType.VERTEX, modifiedEntityVsh, true, true
        ));

        // Paired eligibility requires BOTH VS and FS to be unmodified vanilla
        assertTrue(Shader2PipelineCoordinator.isPairedVanillaEligible(
            NonTerrainShaderOptimizer.SHADER_ENTITY, rawEntityVsh, rawEntityFsh
        ));
        assertFalse(Shader2PipelineCoordinator.isPairedVanillaEligible(
            NonTerrainShaderOptimizer.SHADER_ENTITY, modifiedEntityVsh, rawEntityFsh
        ));

        // When paired context is NONE (VS replaced by pack), FS keeps vanilla varying layout
        String unpairedFsh = Shader2PipelineCoordinator.transformShader(
            NonTerrainShaderOptimizer.SHADER_ENTITY, rawEntityFsh, ShaderType.FRAGMENT, ShaderDefines.EMPTY,
            Shader2PipelineCoordinator.PairedPipelineContext.NONE
        );
        assertTrue(unpairedFsh.contains("in float sphericalVertexDistance;"));
        assertTrue(unpairedFsh.contains("in float cylindricalVertexDistance;"));
        assertFalse(unpairedFsh.contains("bore_fogDistances"));
    }

    @Test
    void explicitFloat16StrictlyGatedByDeviceCapabilityAndMasterToggle() throws Exception {
        ShaderPackCompatGuard.setProbeForTesting(probe(false, false, false, false));
        String rawGlint = readJarShader("assets/minecraft/shaders/core/glint.fsh");
        String rawGui = readJarShader("assets/minecraft/shaders/core/gui.fsh");
        String rawPosTex = readJarShader("assets/minecraft/shaders/core/position_tex_color.fsh");
        String rawText = readJarShader("assets/minecraft/shaders/core/text.fsh");

        // Device lacks shaderFloat16 -> no float16_t emitted
        Shader2Caps.setShaderFloat16ForTesting(false);
        assertFalse(Shader2Caps.hasShaderFloat16());
        assertFalse(Shader2Caps.isExplicitFloat16Active());
        assertEquals(rawGlint, Shader2PipelineCoordinator.transformShader(
            NonTerrainShaderOptimizer.SHADER_GLINT, rawGlint, ShaderType.FRAGMENT, ShaderDefines.EMPTY
        ));

        // Device supports shaderFloat16 -> explicit float16_t emitted on world glint shader,
        // while GUI/HUD/text shaders stay strictly FP32.
        Shader2Caps.setShaderFloat16ForTesting(true);
        assertTrue(Shader2Caps.isExplicitFloat16Active());
        String fp16Glint = Shader2PipelineCoordinator.transformShader(
            NonTerrainShaderOptimizer.SHADER_GLINT, rawGlint, ShaderType.FRAGMENT, ShaderDefines.EMPTY
        );
        assertTrue(fp16Glint.contains("GL_EXT_shader_explicit_arithmetic_types_float16"));
        assertTrue(fp16Glint.contains("f16vec4"));

        assertEquals(rawGui, Shader2PipelineCoordinator.transformShader(
            NonTerrainShaderOptimizer.SHADER_GUI, rawGui, ShaderType.FRAGMENT, ShaderDefines.EMPTY
        ));
        assertEquals(rawPosTex, Shader2PipelineCoordinator.transformShader(
            NonTerrainShaderOptimizer.SHADER_POSITION_TEX_COLOR, rawPosTex, ShaderType.FRAGMENT, ShaderDefines.EMPTY
        ));
        assertEquals(rawText, Shader2PipelineCoordinator.transformShader(
            NonTerrainShaderOptimizer.SHADER_TEXT, rawText, ShaderType.FRAGMENT, ShaderDefines.EMPTY
        ));

        // Master toggle off -> everything cleanly disabled
        BorealiumServices.setConfig(disabledConfig());
        assertFalse(Shader2Caps.isExplicitFloat16Active());
        assertFalse(Shader2Caps.isOitOptimizationEnabled());
        assertFalse(Shader2Caps.isNonTerrainOptimizationEnabled());
        assertFalse(Shader2Caps.isShadercOptEnabled());
        assertFalse(Shader2Caps.isSpirvDiskCacheEnabled());
        assertEquals(rawGlint, Shader2PipelineCoordinator.transformShader(
            NonTerrainShaderOptimizer.SHADER_GLINT, rawGlint, ShaderType.FRAGMENT, ShaderDefines.EMPTY
        ));
    }

    @Test
    void shader2RevisionAllowlistPolydiumStandDownAndMojImportKeySensitivity() throws Exception {
        assertEquals("p2f5-v5", Shader2Caps.BOREALIUM_SHADER_REV);

        // shaderc -O defaults to ON (backed by driver-keyed persistent SPIR-V disk cache)
        // and is strictly restricted to verified minecraft: and sodium: namespaces.
        assertTrue(Shader2Caps.isShadercOptEnabled());
        assertTrue(Shader2Caps.isShadercOptAllowedForShader("minecraft:core/oit_composite"));
        assertTrue(Shader2Caps.isShadercOptAllowedForShader("sodium:blocks/block_layer_opaque"));
        assertFalse(Shader2Caps.isShadercOptAllowedForShader("polydium:core/custom"));
        assertFalse(Shader2Caps.isShadercOptAllowedForShader("polyblur:post/kawase"));
        assertFalse(Shader2Caps.isShadercOptAllowedForShader(null));

        // Explicit opt-out still disables shaderc -O cleanly
        Shader2Caps.setShadercOptEnabled(false);
        assertFalse(Shader2Caps.isShadercOptEnabled());
        assertFalse(Shader2Caps.isShadercOptAllowedForShader("minecraft:core/oit_composite"));
        assertFalse(Shader2Caps.isShadercOptAllowedForShader("sodium:blocks/block_layer_opaque"));
        Shader2Caps.setShadercOptEnabled(true);

        // #moj_import directives hashed identically to #include
        String mojSrc = "#version 330\n#moj_import <minecraft:fog.glsl>\nvoid main() {}\n";
        String fp1 = SpirvDiskCache.computeIncludesFingerprint(mojSrc, Map.of("minecraft:fog.glsl", "// a")::get);
        String fp2 = SpirvDiskCache.computeIncludesFingerprint(mojSrc, Map.of("minecraft:fog.glsl", "// b")::get);
        assertFalse(fp1.isEmpty());
        assertNotEquals(fp1, fp2);

        // 13-arg cache key differentiates FP16 and external shader-pack state
        String kFp32 = SpirvDiskCache.computeKey("26.3", Shader2Caps.BOREALIUM_SHADER_REV, "minecraft:core/entity",
            ShaderType.FRAGMENT, true, true, false, 2, false, false, ShaderDefines.EMPTY, mojSrc, fp1);
        String kFp16 = SpirvDiskCache.computeKey("26.3", Shader2Caps.BOREALIUM_SHADER_REV, "minecraft:core/entity",
            ShaderType.FRAGMENT, true, true, false, 2, true, false, ShaderDefines.EMPTY, mojSrc, fp1);
        String kExtPack = SpirvDiskCache.computeKey("26.3", Shader2Caps.BOREALIUM_SHADER_REV, "minecraft:core/entity",
            ShaderType.FRAGMENT, true, true, false, 2, false, true, ShaderDefines.EMPTY, mojSrc, fp1);
        assertNotEquals(kFp32, kFp16);
        assertNotEquals(kFp32, kExtPack);

        // Polydium stands down Borealium's SPIR-V disk cache, while ALLOWING explicit FP16 by default
        // (live-verified clean on Polydium 1.5.3 + AGX3B) and SHA-256-verified paired VS+FS varying packing.
        Shader2Caps.setShaderFloat16ForTesting(true);
        ModCompatMatrix polydiumMatrix = ModCompatMatrix.detect(new ModCompatMatrix.ModProbe() {
            @Override public boolean isModLoaded(String modId) { return "polydium".equals(modId); }
            @Override public Optional<String> getModVersion(String modId) { return Optional.empty(); }
        }, () -> false);
        ModCompatMatrix.setInstanceForTesting(polydiumMatrix);
        assertFalse(Shader2Caps.isSpirvDiskCacheEnabled());
        assertTrue(Shader2Caps.isFp16AllowedUnderPolydium(), "FP16 under Polydium must default to true");
        assertTrue(Shader2Caps.shouldRequestShaderFloat16FeatureSet(), "Polydium allows FP16 feature set by default");
        assertTrue(Shader2Caps.isExplicitFloat16Active(), "Polydium allows FP16 shader rewrites by default");

        // Explicit opt-out still disables FP16 under Polydium
        Shader2Caps.setFp16WithPolydiumForTesting(false);
        assertFalse(Shader2Caps.shouldRequestShaderFloat16FeatureSet());
        assertFalse(Shader2Caps.isExplicitFloat16Active());
        Shader2Caps.setFp16WithPolydiumForTesting(null);

        String rawEntityVsh = readJarShader("assets/minecraft/shaders/core/entity.vsh");
        String rawEntityFsh = readJarShader("assets/minecraft/shaders/core/entity.fsh");
        Identifier entityId = Identifier.parse(NonTerrainShaderOptimizer.SHADER_ENTITY);
        RenderPipeline entityPipeline = RenderPipeline.builder()
            .withLocation(Identifier.parse("minecraft:test_entity_polydium"))
            .withVertexShader(entityId)
            .withFragmentShader(entityId)
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
            .withVertexBinding(0, DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP)
            .build();

        ShaderSource vanillaSource = fakeShaderSource(Map.of(
            entityId + "|VERTEX", rawEntityVsh,
            entityId + "|FRAGMENT", rawEntityFsh
        ));
        Shader2PipelineCoordinator.PairedPipelineContext ctxVanilla =
            Shader2PipelineCoordinator.evaluatePairedContext(entityPipeline, vanillaSource);
        assertTrue(ctxVanilla.allowsPairedVaryingFor(NonTerrainShaderOptimizer.SHADER_ENTITY),
            "Vanilla-hashed paired VS+FS must remain enabled under Polydium");

        ShaderSource polydiumInstancedSource = fakeShaderSource(Map.of(
            entityId + "|VERTEX", rawEntityVsh + "\n// polydium instanced entity override\n",
            entityId + "|FRAGMENT", rawEntityFsh
        ));
        Shader2PipelineCoordinator.PairedPipelineContext ctxInstanced =
            Shader2PipelineCoordinator.evaluatePairedContext(entityPipeline, polydiumInstancedSource);
        assertFalse(ctxInstanced.allowsPairedVaryingFor(NonTerrainShaderOptimizer.SHADER_ENTITY),
            "Polydium-modified instancing VS must fail SHA-256 check and skip paired varying packing");
    }

    @Test
    void cacheStampDefinesPartitionPolydiumSpirvCacheAcrossAllToggles() {
        ShaderPackCompatGuard.setProbeForTesting(probe(false, false, false, false));
        ShaderDefines base = ShaderDefines.builder().define("NO_OVERLAY").build();
        Shader2PipelineCoordinator.PairedPipelineContext pairedEntity =
            new Shader2PipelineCoordinator.PairedPipelineContext(NonTerrainShaderOptimizer.SHADER_ENTITY, true);

        ShaderDefines stampedDefault = Shader2PipelineCoordinator.stampCacheDefines(
            NonTerrainShaderOptimizer.SHADER_ENTITY, ShaderType.VERTEX, base, pairedEntity
        );
        assertTrue(Shader2PipelineCoordinator.hasCacheStamp(stampedDefault));
        assertTrue(stampedDefault.flags().contains("NO_OVERLAY"), "Existing defines must be preserved");
        assertSame(
            stampedDefault,
            Shader2PipelineCoordinator.stampCacheDefines(
                NonTerrainShaderOptimizer.SHADER_ENTITY, ShaderType.VERTEX, stampedDefault, pairedEntity
            ),
            "Re-stamping already-stamped defines must be idempotent"
        );

        // Toggling shaderc -O (ON default -> OFF) changes the stamp
        Shader2Caps.setShadercOptEnabled(false);
        ShaderDefines stampedOptOff = Shader2PipelineCoordinator.stampCacheDefines(
            NonTerrainShaderOptimizer.SHADER_ENTITY, ShaderType.VERTEX, base, pairedEntity
        );
        assertNotEquals(stampedDefault, stampedOptOff, "shaderc -O vs -O0 must produce distinct stamps");
        Shader2Caps.setShadercOptEnabled(true);

        // Explicit depth suppression changes the stamp
        Shader2Caps.setOsNameForTesting("Linux");
        assertTrue(Shader2Caps.shouldSuppressExplicitDepthForDeviceName("Apple M4 Max (G16C B1)"));
        ShaderDefines stampedExplicitDepthOff = Shader2PipelineCoordinator.stampCacheDefines(
            NonTerrainShaderOptimizer.SHADER_ENTITY, ShaderType.VERTEX, base, pairedEntity
        );
        assertNotEquals(stampedDefault, stampedExplicitDepthOff, "explicitDepthSuppressed must partition cache key");

        // FP16 state changes the stamp
        Shader2Caps.setShaderFloat16ForTesting(true);
        ShaderDefines stampedFp16 = Shader2PipelineCoordinator.stampCacheDefines(
            NonTerrainShaderOptimizer.SHADER_ENTITY, ShaderType.FRAGMENT, base, pairedEntity
        );
        Shader2Caps.setShaderFloat16ForTesting(false);
        ShaderDefines stampedFp32 = Shader2PipelineCoordinator.stampCacheDefines(
            NonTerrainShaderOptimizer.SHADER_ENTITY, ShaderType.FRAGMENT, base, pairedEntity
        );
        assertNotEquals(stampedFp16, stampedFp32, "FP16 vs FP32 must produce distinct stamps");

        // Entity premul active (default) vs excluded (GLINT) produces distinct stamps
        ShaderDefines glintDefs = ShaderDefines.builder().define("GLINT").build();
        int maskPremul = Shader2PipelineCoordinator.computeCacheStampMask(
            NonTerrainShaderOptimizer.SHADER_ENTITY, ShaderType.VERTEX, base, pairedEntity
        );
        int maskGlint = Shader2PipelineCoordinator.computeCacheStampMask(
            NonTerrainShaderOptimizer.SHADER_ENTITY, ShaderType.VERTEX, glintDefs, pairedEntity
        );
        assertNotEquals(0, maskPremul & Shader2PipelineCoordinator.STAMP_BIT_ENTITY_COLOR_PREMUL);
        assertEquals(0, maskGlint & Shader2PipelineCoordinator.STAMP_BIT_ENTITY_COLOR_PREMUL);

        // Master toggle OFF returns original defines untouched (pure vanilla key)
        BorealiumServices.setConfig(disabledConfig());
        assertSame(
            base,
            Shader2PipelineCoordinator.stampCacheDefines(
                NonTerrainShaderOptimizer.SHADER_ENTITY, ShaderType.VERTEX, base, pairedEntity
            )
        );
    }

    @Test
    void guiDiscardStripStrictlyRequiresDepthWriteOffAndZeroAlphaNoOpBlend() throws Exception {
        ShaderPackCompatGuard.setProbeForTesting(probe(false, false, false, false));
        String rawGui = readJarShader("assets/minecraft/shaders/core/gui.fsh");
        String rawPosTex = readJarShader("assets/minecraft/shaders/core/position_tex_color.fsh");
        Identifier guiId = Identifier.parse(NonTerrainShaderOptimizer.SHADER_GUI);
        Identifier posTexId = Identifier.parse(NonTerrainShaderOptimizer.SHADER_POSITION_TEX_COLOR);

        // Zero-alpha no-op blend predicates
        assertTrue(Shader2PipelineCoordinator.isZeroAlphaNoOpBlend(BlendFunction.TRANSLUCENT));
        assertTrue(Shader2PipelineCoordinator.isZeroAlphaNoOpBlend(BlendFunction.LIGHTNING));
        assertFalse(Shader2PipelineCoordinator.isZeroAlphaNoOpBlend(BlendFunction.INVERT));
        assertFalse(Shader2PipelineCoordinator.isZeroAlphaNoOpBlend(BlendFunction.OVERLAY));
        assertFalse(Shader2PipelineCoordinator.isZeroAlphaNoOpBlend(BlendFunction.ADDITIVE));
        assertFalse(Shader2PipelineCoordinator.isZeroAlphaNoOpBlend(BlendFunction.TRANSLUCENT_PREMULTIPLIED_ALPHA));
        assertFalse(Shader2PipelineCoordinator.isZeroAlphaNoOpBlend(BlendFunction.MAX));
        assertFalse(Shader2PipelineCoordinator.isZeroAlphaNoOpBlend(BlendFunction.GLINT));

        ShaderSource src = fakeShaderSource(Map.of(
            guiId + "|FRAGMENT", rawGui,
            posTexId + "|FRAGMENT", rawPosTex
        ));

        // 1. Depth-write OFF + TRANSLUCENT -> ELIGIBLE
        RenderPipeline guiOk = RenderPipeline.builder()
            .withLocation(Identifier.parse("minecraft:test_gui_ok"))
            .withVertexShader(guiId)
            .withFragmentShader(guiId)
            .withDepthStencilState(new DepthStencilState(CompareOp.ALWAYS_PASS, false))
            .withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT))
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
            .withVertexBinding(0, DefaultVertexFormat.POSITION_COLOR)
            .build();
        var ctxOk = Shader2PipelineCoordinator.evaluatePairedContext(guiOk, src);
        assertTrue(ctxOk.allowsGuiDiscardStripFor(NonTerrainShaderOptimizer.SHADER_GUI));
        String optGui = Shader2PipelineCoordinator.transformShader(
            NonTerrainShaderOptimizer.SHADER_GUI, rawGui, ShaderType.FRAGMENT, ShaderDefines.EMPTY, ctxOk
        );
        assertFalse(optGui.contains("discard"), "Eligible GUI shader must strip discard");
        assertFalse(optGui.contains("float16_t"), "GUI shader must remain strictly FP32");

        // 2. Depth-write ON + TRANSLUCENT -> REJECTED
        RenderPipeline guiDepthWrite = RenderPipeline.builder()
            .withLocation(Identifier.parse("minecraft:test_gui_depth"))
            .withVertexShader(posTexId)
            .withFragmentShader(posTexId)
            .withDepthStencilState(new DepthStencilState(CompareOp.LESS_THAN_OR_EQUAL, true))
            .withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT))
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
            .withVertexBinding(0, DefaultVertexFormat.POSITION_TEX_COLOR)
            .build();
        var ctxDepth = Shader2PipelineCoordinator.evaluatePairedContext(guiDepthWrite, src);
        assertFalse(ctxDepth.allowsGuiDiscardStripFor(NonTerrainShaderOptimizer.SHADER_POSITION_TEX_COLOR));
        assertEquals(rawPosTex, Shader2PipelineCoordinator.transformShader(
            NonTerrainShaderOptimizer.SHADER_POSITION_TEX_COLOR, rawPosTex, ShaderType.FRAGMENT, ShaderDefines.EMPTY, ctxDepth
        ));

        // 3. Depth-write OFF + INVERT blend -> REJECTED
        RenderPipeline guiInvert = RenderPipeline.builder()
            .withLocation(Identifier.parse("minecraft:test_gui_invert"))
            .withVertexShader(guiId)
            .withFragmentShader(guiId)
            .withDepthStencilState(new DepthStencilState(CompareOp.ALWAYS_PASS, false))
            .withColorTargetState(new ColorTargetState(BlendFunction.INVERT))
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
            .withVertexBinding(0, DefaultVertexFormat.POSITION_COLOR)
            .build();
        assertFalse(Shader2PipelineCoordinator.isGuiDiscardStripPipelineEligible(guiInvert));

        // 4. Depth-write OFF + unblended -> REJECTED
        RenderPipeline guiUnblended = RenderPipeline.builder()
            .withLocation(Identifier.parse("minecraft:test_gui_unblended"))
            .withVertexShader(guiId)
            .withFragmentShader(guiId)
            .withDepthStencilState(new DepthStencilState(CompareOp.ALWAYS_PASS, false))
            .withColorTargetState(ColorTargetState.DEFAULT)
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
            .withVertexBinding(0, DefaultVertexFormat.POSITION_COLOR)
            .build();
        assertFalse(Shader2PipelineCoordinator.isGuiDiscardStripPipelineEligible(guiUnblended));
    }

    @Test
    void spirvDiskCacheKeyDeterminismRoundTripAndCorruptionRecovery() throws Exception {
        SpirvDiskCache cache = new SpirvDiskCache(tempDir.resolve("spirv-cache"));
        ShaderDefines d1 = ShaderDefines.builder().define("OIT").define("OIT_WAVELET_RANK", 2).build();
        ShaderDefines d2 = ShaderDefines.builder().define("OIT_WAVELET_RANK", 2).define("OIT").build();
        ShaderDefines d3 = ShaderDefines.builder().define("OIT_WAVELET_RANK", 3).define("OIT").build();

        String src = "#version 330\n#include <minecraft:oit.glsl>\nvoid main() {}\n";
        Map<String, String> incA = Map.of(
            "minecraft:oit.glsl", "#include <minecraft:oit_sample.glsl>\n",
            "minecraft:oit_sample.glsl", "// v1"
        );
        Map<String, String> incB = Map.of(
            "minecraft:oit.glsl", "#include <minecraft:oit_sample.glsl>\n",
            "minecraft:oit_sample.glsl", "// v2"
        );
        String fpA = SpirvDiskCache.computeIncludesFingerprint(src, incA::get);
        String fpB = SpirvDiskCache.computeIncludesFingerprint(src, incB::get);
        assertNotEquals(fpA, fpB, "Include change must invalidate cache fingerprint");

        String k1 = SpirvDiskCache.computeKey("26.3", "p2f1-v1", "minecraft:core/oit_composite",
            ShaderType.FRAGMENT, true, true, false, 2, d1, src, fpA);
        String k2 = SpirvDiskCache.computeKey("26.3", "p2f1-v1", "minecraft:core/oit_composite",
            ShaderType.FRAGMENT, true, true, false, 2, d2, src, fpA);
        String k3 = SpirvDiskCache.computeKey("26.3", "p2f1-v1", "minecraft:core/oit_composite",
            ShaderType.FRAGMENT, true, true, false, 2, d3, src, fpA);
        String k4 = SpirvDiskCache.computeKey("26.3", "p2f1-v1", "minecraft:core/oit_composite",
            ShaderType.FRAGMENT, true, true, false, 0, d1, src, fpA);
        String k5 = SpirvDiskCache.computeKey("26.3", "p2f1-v1", "minecraft:core/oit_composite",
            ShaderType.FRAGMENT, true, true, false, 2, d1, src, fpB);

        assertEquals(k1, k2, "Define insertion order must not change key");
        assertNotEquals(k1, k3, "Define value change must change key");
        assertNotEquals(k1, k4, "shaderc opt level change must change key");
        assertNotEquals(k1, k5, "Transitive include change must change key");

        // Miss -> store -> hit -> native buffer round-trip
        assertNull(cache.load(k1));
        assertEquals(1, cache.misses());

        // Structurally valid minimal SPIR-V 1.5 module: 5-word header (bound=10) + OpFunction + OpFunctionEnd
        byte[] fakeValidSpv = java.nio.ByteBuffer.allocate(11 * 4)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .putInt(0x07230203)          // magic
            .putInt(0x00010500)          // SPIR-V 1.5
            .putInt(0)                   // generator
            .putInt(10)                  // bound
            .putInt(0)                   // schema
            .putInt((5 << 16) | 54)      // OpFunction (wc=5)
            .putInt(1).putInt(2).putInt(0).putInt(3)
            .putInt((1 << 16) | 56)      // OpFunctionEnd (wc=1)
            .array();

        assertTrue(SpirvDiskCache.isValidSpirv(fakeValidSpv));
        cache.store(k1, fakeValidSpv);
        assertEquals(1, cache.stores());

        byte[] loaded = cache.load(k1);
        assertArrayEquals(fakeValidSpv, loaded);
        assertEquals(1, cache.hits());

        ByteBuffer nativeBuf = SpirvDiskCache.allocateNativeSpvBuffer(loaded);
        try {
            byte[] snap = SpirvDiskCache.copyBufferBytes(nativeBuf);
            assertArrayEquals(fakeValidSpv, snap);
        } finally {
            MemoryUtil.memFree(nativeBuf);
        }

        // Corrupt entry on disk is rejected and deleted safely
        Path entryFile = cache.cacheRoot().resolve(k1.substring(0, 2)).resolve(k1 + ".spv");
        Files.write(entryFile, new byte[]{1, 2, 3, 4});
        assertNull(cache.load(k1));
        assertFalse(Files.exists(entryFile), "Corrupted SPIR-V cache file should be evicted");
    }

    private static String readJarShader(String entryPath) throws Exception {
        try (ZipFile zip = new ZipFile(MC_JAR.toFile())) {
            return new String(zip.getInputStream(zip.getEntry(entryPath)).readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static ShaderSource fakeShaderSource(Map<String, String> shaders) {
        return new ShaderSource() {
            @Override
            public String getShader(Identifier id, ShaderType type) {
                return shaders.get(id + "|" + type);
            }

            @Override
            public CachedIncludeSource getInclude(Identifier id) {
                return null;
            }

            @Override
            public void close() {}
        };
    }

    private static ShaderPackCompatGuard.Probe probe(
        boolean irisLoaded, boolean irisActive, boolean vitrailLoaded, boolean vitrailActive
    ) {
        return new ShaderPackCompatGuard.Probe() {
            @Override public boolean isIrisLoaded() { return irisLoaded; }
            @Override public boolean isIrisPackActive() { return irisActive; }
            @Override public boolean isVitrailLoaded() { return vitrailLoaded; }
            @Override public boolean isVitrailPackActive() { return vitrailActive; }
        };
    }

    private static BorealiumConfigView disabledConfig() {
        return new BorealiumConfigView() {
            @Override public boolean enabled() { return false; }
            @Override public boolean tbdrShaderOpt() { return true; }
            @Override public boolean fastNearestSampling() { return true; }
            @Override public boolean fp16ShaderMath() { return true; }
            @Override public boolean earlyFragmentTests() { return true; }
            @Override public boolean neonQuadOptimizer() { return true; }
            @Override public boolean greedyQuadMerging() { return false; }
            @Override public boolean umaZeroCopyStaging() { return true; }
            @Override public int stagingRingMiB() { return 64; }
            @Override public boolean frontToBackSorting() { return true; }
            @Override public boolean tightAabbCulling() { return true; }
            @Override public boolean vulkanHiZCulling() { return true; }
            @Override public boolean indirectBatchConsolidation() { return true; }
            @Override public boolean pCoreThreadPinning() { return true; }
            @Override public int chunkBuilderThreadsOverride() { return 0; }
            @Override public boolean entityParticleOpt() { return true; }
            @Override public boolean f3TelemetryOverlay() { return true; }
        };
    }
}
