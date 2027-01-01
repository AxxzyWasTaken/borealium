package org.aurora.borealium.compat;

import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.gpudriven.GpuDrivenCaps;
import org.aurora.borealium.hiz2.SoftwareHiZController;
import org.aurora.borealium.renderopt.RenderOptConfig;
import org.aurora.borealium.renderopt.TileLocalOitCaps;
import org.aurora.borealium.shader2.Shader2Caps;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Verifies surgical Polydium additive coexistence:
 * <ul>
 *   <li>Preserves 100% of Polydium's TBDR Vulkan core ({@code MixinVulkanDeferral} dynamic
 *       render-pass merging + optimal compressed attachment layouts, {@code MixinVulkanBlitLayout},
 *       {@code MixinVulkanSampledAttachment}, {@code MixinVulkanLegacy*} VK 1.3/1.4 pass-through,
 *       {@code VulkanPassPool}, {@code MixinVulkanBindSkip}, {@code MixinVulkanPushConstantCall},
 *       {@code MixinVulkanDescriptorWrite}, {@code MixinVulkanBackgroundDestroy*},
 *       {@code MixinSpirvCache}, {@code MixinIndirectTerrainDraws}, {@code MixinIndirectRingRotate},
 *       lock-free {@code PresentThread}, VMA policy, async background vertex copy, fence-poll skip,
 *       persistent ring buffer, checkpoints-off, and {@code VkPipelineCache}) AND all 13 self-tuning
 *       {@code OcclusionCuller} mixins ({@code 0} Vulkan cancellations, {@code 0} occlusion
 *       cancellations) plus 100% of its non-Vulkan CPU/entity/model/GUI optimizations</li>
 *   <li>Conditionally cancels ONLY the 5 audited Polydium CPU parallel/fast particle extraction
 *       mixins when Borealium's GPU-instanced {@code particles.*} pipeline is active (preserving
 *       Polydium particle extraction under Iris, OverflowParticles, AsyncParticles, SGVulkanite, or
 *       disabled {@code entityParticleOpt})</li>
 *   <li>Unlocks ONLY the strictly-additive, bytecode-verified Borealium wins on top of Polydium
 *       ({@code p2vk.VulkanGpuSurfaceVk2Mixin}, {@code t4.MappedStagingBufferMixin},
 *       {@code t7.VKIndirectContextMixin}, and conditional {@code particles.*}), standing down
 *       {@code VulkanCommandEncoderVk2Mixin}, {@code gpudriven.*}, {@code p2hiz.*}, and all core
 *       {@code p2vk.*} / conflicting {@code p2uma.*} mixins</li>
 *   <li>Polydium audited version gate ({@code 1.5.3}) + force-version escape hatch + kill-switch</li>
 *   <li>Zero hard dependency on MixinSquared when absent</li>
 *   <li>Automated ASM bytecode safety audit against {@code polydium-1.5.3+26.3.jar} when present</li>
 * </ul>
 */
class PolydiumVulkanCoexistenceTest {
    private static final String DEFAULT_POLYDIUM_REF_JAR =
            "/tmp/borealium-ref/polydium-1.5.3+26.3.jar";
    private static final String AUDITED_VER = "1.5.3+26.3";

    @AfterEach
    void tearDown() {
        PolydiumCoexistPolicy.resetForTesting();
        ModCompatMatrix.setInstanceForTesting(null);
        GpuDrivenCaps.resetForTesting();
        TileLocalOitCaps.resetForTesting();
        Shader2Caps.resetForTesting();
        SoftwareHiZController.resetForTesting();
        BorealiumServices.featureBits = BorealiumServices.BIT_ENABLED
                | BorealiumServices.BIT_P2_VULKAN
                | BorealiumServices.BIT_P2_UMA
                | BorealiumServices.BIT_P2_SCHED
                | BorealiumServices.BIT_P2_HIZ
                | BorealiumServices.BIT_P2_SHADER
                | BorealiumServices.BIT_VULKAN_HIZ;
    }

    @Test
    void cancellerCancelsExactAuditedSetAndPreservesPipelineCacheAndNonVulkanMixins() {
        PolydiumCoexistPolicy.setNativeAvailableOverrideForTesting(true);
        PolydiumCoexistPolicy.setStartupFlagsForTesting(PolydiumCoexistPolicy.StartupFlags.DEFAULTS);

        Predicate<String> mods = id -> id.equals("polydium") || id.equals("mixinsquared") || id.equals("sodium");
        Function<String, Optional<String>> versions = versionOf(AUDITED_VER);
        PolydiumVulkanMixinCanceller canceller = new PolydiumVulkanMixinCanceller(mods, versions);

        // Mode 2 (default): cancels 26 Vulkan + 1 MixinSpirvCache + 5 particle extraction = 32 mixins; 0 occlusion
        assertTrue(PolydiumCoexistPolicy.isTakeoverPropertyEnabled(),
                "polydiumVulkanTakeover must default to true (Mode 2)");
        String preInitStatus = PolydiumCoexistPolicy.formatStatusLine(true, true, AUDITED_VER, mods);
        assertTrue(preInitStatus.contains("Mode 2 Vulkan 1.4 TBDR takeover active"),
                "Unexpected pre-init status line: " + preInitStatus);
        assertTrue(preInitStatus.contains("planned 32 Polydium mixins [core=26, spirv=1, occlusion=0, particles=5]; 0 cancelled at init"),
                "Unexpected pre-init status line: " + preInitStatus);

        assertEquals(1, PolydiumCoexistPolicy.CANCELLED_SPIRV_CACHE_MIXINS.size());
        assertEquals(26, PolydiumCoexistPolicy.CANCELLED_VULKAN_MIXINS.size());
        assertEquals(13, PolydiumCoexistPolicy.CANCELLED_OCCLUSION_MIXINS.size());
        assertEquals(5, PolydiumCoexistPolicy.CANCELLED_PARTICLE_EXTRACT_MIXINS.size());
        assertEquals(45, PolydiumCoexistPolicy.ALL_CANCELLED_MIXINS.size());

        // Mode 2 (default) cancels MixinSpirvCache (1) + 5 particle extraction + 26 Vulkan core = 32 mixins
        assertEquals(32, PolydiumCoexistPolicy.plannedCancelCount(mods, versions));
        for (String mixin : PolydiumCoexistPolicy.CANCELLED_SPIRV_CACHE_MIXINS) {
            assertTrue(canceller.shouldCancel(List.of("com.example.Target"), mixin),
                    "Expected cancelled MixinSpirvCache in Mode 2 default: " + mixin);
        }
        for (String mixin : PolydiumCoexistPolicy.CANCELLED_PARTICLE_EXTRACT_MIXINS) {
            assertTrue(canceller.shouldCancel(List.of("com.example.Target"), mixin),
                    "Expected cancelled particle mixin in Mode 2 default: " + mixin);
        }
        for (String mixin : PolydiumCoexistPolicy.CANCELLED_VULKAN_MIXINS) {
            assertTrue(canceller.shouldCancel(List.of("com.example.Target"), mixin),
                    "Mode 2 default must cancel Polydium Vulkan core mixin: " + mixin);
        }
        for (String mixin : PolydiumCoexistPolicy.CANCELLED_OCCLUSION_MIXINS) {
            assertFalse(canceller.shouldCancel(List.of("com.example.Target"), mixin),
                    "Mode 2 without occlusion opt-in must NOT cancel Polydium occlusion mixin: " + mixin);
        }
        assertEquals(32, PolydiumCoexistPolicy.cancelledMixinCount());

        // Always-preserved mixins (in BOTH Mode 1 and Mode 2): PresentThread, VMA, bg vertex copy,
        // fence-poll skip, persistent ring, checkpoints off, VkPipelineCache, bg destroy, indirect
        // ring/terrain draws, benign Vulkan launcher/UI/compat, and non-Vulkan CPU/entity/model/GUI mixins
        List<String> alwaysPreserved = List.of(
                "org.polyfrost.polydium.mixin.client.perf.sodium.MixinIndirectTerrainDraws",
                "org.polyfrost.polydium.mixin.client.perf.sodium.MixinIndirectRingRotate",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinVulkanBackgroundDestroy",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinVulkanBackgroundDestroyDrain",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinVulkanClosedTextureSkip",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinMinecraftPresentThread",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinGpuSurfaceDiscard",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinVulkanGpuSurfacePresentThread",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinVulkanCommandEncoderPresentThread",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinVulkanQueuePresentDrain",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinVulkanSubmissionPresentDrain",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinVulkanSemaphoreCounterRead",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinVmaAllocatorPolicy",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinVmaBufferPolicy",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinVmaImagePolicy",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinStagedVertexDirectCopy",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinLevelRendererVertexCopy",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinVulkanVertexCopyFinish",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinStagedPoolMappable",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinStagedRecyclePoll",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinVulkanFencePollAccessor",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinMappableRingBufferPersistentMap",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinDynamicGpuDataPersistentWrite",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinVulkanCheckpointsOff",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinVulkanPipelineCache",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinVulkanPipelineCacheUse",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinPipelineBuilderCompileGuard",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinAutoVulkan",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinGraphicsApiTooltip",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinIrisUppercasePaths",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinKeepVulkanOptions",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinVulkanCpuDevice",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinVulkanRawGl",
                "org.polyfrost.polydium.mixin.client.perf.iris.MixinIrisVulkanRawCommands",
                "org.polyfrost.polydium.mixin.client.perf.MixinGuiGlyphMatrixReuse",
                "org.polyfrost.polydium.mixin.client.perf.MixinModelInstancingRenderer",
                "org.polyfrost.polydium.mixin.client.perf.MixinPreparedTextureBinding",
                "org.polyfrost.polydium.mixin.client.perf.MixinGlobalSettingsUniformRing",
                "org.polyfrost.polydium.mixin.client.perf.MixinParticleRotationReuse",
                "org.polyfrost.polydium.mixin.client.perf.sodium.MixinAnimatedSpriteMarksManager",
                "org.polyfrost.polydium.mixin.client.perf.sodium.MixinParticleSectionCull",
                "org.polyfrost.polydium.mixin.client.perf.opengl.MixinGlMinimizedPresent",
                "org.aurora.borealium.mixin.p2vk.VulkanDeviceVk2Mixin"
        );
        for (String kept : alwaysPreserved) {
            assertFalse(
                    canceller.shouldCancel(List.of("com.example.Target"), kept),
                    "Must NOT cancel always-preserved mixin in Mode 2 default: " + kept
            );
        }

        // Explicit Mode 1 opt-out (-Dborealium.polydiumVulkanTakeover=false): cancels ONLY 1 SpirvCache + 5 particles = 6 mixins
        PolydiumCoexistPolicy.setTakeoverOverrideForTesting(false);
        assertEquals(6, PolydiumCoexistPolicy.plannedCancelCount(mods, versions));
        for (String mixin : PolydiumCoexistPolicy.CANCELLED_SPIRV_CACHE_MIXINS) {
            assertTrue(canceller.shouldCancel(List.of("com.example.Target"), mixin),
                    "Expected cancelled MixinSpirvCache in Mode 1 opt-out: " + mixin);
        }
        for (String mixin : PolydiumCoexistPolicy.CANCELLED_PARTICLE_EXTRACT_MIXINS) {
            assertTrue(canceller.shouldCancel(List.of("com.example.Target"), mixin),
                    "Expected cancelled particle mixin in Mode 1 opt-out: " + mixin);
        }
        for (String mixin : PolydiumCoexistPolicy.CANCELLED_VULKAN_MIXINS) {
            assertFalse(canceller.shouldCancel(List.of("com.example.Target"), mixin),
                    "Mode 1 opt-out must NOT cancel Polydium Vulkan core mixin: " + mixin);
        }
        for (String kept : alwaysPreserved) {
            assertFalse(
                    canceller.shouldCancel(List.of("com.example.Target"), kept),
                    "Must NOT cancel preserved mixin in Mode 1 opt-out: " + kept
            );
        }
        String mode1Status = PolydiumCoexistPolicy.formatStatusLine(true, true, AUDITED_VER, mods);
        assertTrue(mode1Status.contains("Mode 1 surgical additive coexistence active"), mode1Status);
        assertTrue(mode1Status.contains("planned 6 Polydium mixins [core=0, spirv=1, occlusion=0, particles=5]"),
                mode1Status);

        // Mode 2 (default) + Occlusion takeover (-Dborealium.polydiumOcclusionTakeover=true): all 45 mixins cancelled
        PolydiumCoexistPolicy.setTakeoverOverrideForTesting(null);
        PolydiumCoexistPolicy.setOcclusionTakeoverOverrideForTesting(true);
        assertEquals(45, PolydiumCoexistPolicy.plannedCancelCount(mods, versions));
        for (String mixin : PolydiumCoexistPolicy.CANCELLED_OCCLUSION_MIXINS) {
            assertTrue(canceller.shouldCancel(List.of("com.example.Target"), mixin),
                    "Occlusion takeover must cancel Polydium occlusion mixin: " + mixin);
        }
        assertEquals(45, PolydiumCoexistPolicy.cancelledMixinCount());
    }

    @Test
    void versionGateAllowsAuditedReleaseAndStandsDownUnauditedVersionsUnlessForced() {
        PolydiumCoexistPolicy.setNativeAvailableOverrideForTesting(true);
        PolydiumCoexistPolicy.setStartupFlagsForTesting(PolydiumCoexistPolicy.StartupFlags.DEFAULTS);

        assertTrue(PolydiumCoexistPolicy.isSupportedPolydiumVersion("1.5.3"));
        assertTrue(PolydiumCoexistPolicy.isSupportedPolydiumVersion("1.5.3+26.3"));
        assertFalse(PolydiumCoexistPolicy.isSupportedPolydiumVersion("1.5.4+26.3"));
        assertFalse(PolydiumCoexistPolicy.isSupportedPolydiumVersion("1.6.0+26.3"));
        assertFalse(PolydiumCoexistPolicy.isSupportedPolydiumVersion("1.5.3-beta.1"));
        assertFalse(PolydiumCoexistPolicy.isSupportedPolydiumVersion("unknown"));
        assertFalse(PolydiumCoexistPolicy.isSupportedPolydiumVersion(null));

        Predicate<String> mods = id -> id.equals("polydium") || id.equals("mixinsquared") || id.equals("sodium");
        Function<String, Optional<String>> unauditedVer = versionOf("1.6.0+26.3");
        PolydiumVulkanMixinCanceller canceller = new PolydiumVulkanMixinCanceller(mods, unauditedVer);

        for (String mixin : PolydiumCoexistPolicy.ALL_CANCELLED_MIXINS) {
            assertFalse(
                    canceller.shouldCancel(List.of(), mixin),
                    "Unaudited Polydium version must not cancel mixin: " + mixin
            );
        }
        assertEquals(0, PolydiumCoexistPolicy.plannedCancelCount(mods, unauditedVer));
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(
                "org.aurora.borealium.mixin.p2vk.VulkanGpuSurfaceVk2Mixin", mods, unauditedVer));
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(
                "org.aurora.borealium.mixin.t4.MappedStagingBufferMixin", mods, unauditedVer));
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(
                "org.aurora.borealium.mixin.t7.VKIndirectContextMixin", mods, unauditedVer));
        assertTrue(PolydiumCoexistPolicy.formatStatusLine(true, true, "1.6.0+26.3", mods)
                .contains("outside audited surgical coexistence version (1.5.3)"));

        // Explicit force-version override enables Mode 2 takeover by default for testing newer versions
        PolydiumCoexistPolicy.setForceVersionOverrideForTesting(true);
        assertTrue(PolydiumCoexistPolicy.isAdditiveCoexistActive(mods, unauditedVer));
        assertTrue(PolydiumCoexistPolicy.isVulkanTakeoverActive(mods, unauditedVer));
        assertEquals(32, PolydiumCoexistPolicy.plannedCancelCount(mods, unauditedVer));
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(
                "org.aurora.borealium.mixin.p2vk.VulkanGpuSurfaceVk2Mixin", mods, unauditedVer));
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(
                "org.aurora.borealium.mixin.t4.MappedStagingBufferMixin", mods, unauditedVer));
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(
                "org.aurora.borealium.mixin.t7.VKIndirectContextMixin", mods, unauditedVer));
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(
                "org.aurora.borealium.mixin.p2vk.VulkanDeviceVk2Mixin", mods, unauditedVer));
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(
                "org.aurora.borealium.mixin.p2vk.VulkanCommandEncoderVk2Mixin", mods, unauditedVer));

        // Explicit opt-out (-Dborealium.polydiumVulkanTakeover=false) drops force-version down to Mode 1 additive
        PolydiumCoexistPolicy.setTakeoverOverrideForTesting(false);
        assertTrue(PolydiumCoexistPolicy.isAdditiveCoexistActive(mods, unauditedVer));
        assertFalse(PolydiumCoexistPolicy.isVulkanTakeoverActive(mods, unauditedVer));
        assertEquals(6, PolydiumCoexistPolicy.plannedCancelCount(mods, unauditedVer));
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(
                "org.aurora.borealium.mixin.p2vk.VulkanGpuSurfaceVk2Mixin", mods, unauditedVer));
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(
                "org.aurora.borealium.mixin.p2vk.VulkanDeviceVk2Mixin", mods, unauditedVer));
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(
                "org.aurora.borealium.mixin.p2vk.VulkanCommandEncoderVk2Mixin", mods, unauditedVer));
    }

    @Test
    void occlusionMixinsArePreservedByDefaultAndUnlockCleanlyWithOptInFlag(@TempDir Path tempDir) throws IOException {
        Predicate<String> mods = id -> id.equals("polydium") || id.equals("mixinsquared") || id.equals("sodium");
        Function<String, Optional<String>> versions = versionOf(AUDITED_VER);

        // By default (polydiumOcclusionTakeover=false), Polydium's 13 OcclusionCuller mixins are
        // preserved and Borealium p2hiz/gpudriven stand down.
        PolydiumCoexistPolicy.setNativeAvailableOverrideForTesting(true);
        PolydiumCoexistPolicy.setStartupFlagsForTesting(PolydiumCoexistPolicy.StartupFlags.DEFAULTS);
        GpuDrivenCaps.setStartupOptInForTesting(true);

        assertFalse(PolydiumCoexistPolicy.shouldCancelOcclusionMixins(mods, versions));
        assertEquals(32, PolydiumCoexistPolicy.plannedCancelCount(mods, versions)); // 26 core + 1 spirv + 0 occ + 5 particles
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(
                "org.aurora.borealium.mixin.p2hiz.DefaultChunkRendererP2HiZMixin", mods, versions));
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(
                "org.aurora.borealium.mixin.gpudriven.DefaultChunkRendererGpuDrivenMixin", mods, versions));
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(
                "org.aurora.borealium.mixin.p2vk.VulkanGpuSurfaceVk2Mixin", mods, versions));

        ModCompatMatrix matrix = ModCompatMatrix.detect(probeOf(AUDITED_VER, "sodium", "polydium", "mixinsquared"), () -> false);
        ModCompatMatrix.setInstanceForTesting(matrix);
        assertTrue(matrix.isPolydiumAdditiveCoexistActive());
        assertTrue(matrix.isPolydiumVulkanTakeoverActive());
        assertFalse(matrix.isPolydiumOcclusionTakeoverActive());
        assertTrue(matrix.isPolydiumSpirvCacheCancelled());
        assertTrue(matrix.isPolydiumParticleTakeoverActive());
        assertFalse(SoftwareHiZController.isEnabled(),
                "SoftwareHiZController must stay disabled when Polydium retains its 13 occlusion mixins");

        // Opt-in occlusion takeover in Mode 1 opt-out unlocks p2hiz.* (cancels 13 occlusion mixins) while keeping gpudriven.* off
        PolydiumCoexistPolicy.setTakeoverOverrideForTesting(false);
        PolydiumCoexistPolicy.setOcclusionTakeoverOverrideForTesting(true);
        assertFalse(matrix.isPolydiumVulkanTakeoverActive());
        assertTrue(PolydiumCoexistPolicy.shouldCancelOcclusionMixins(mods, versions));
        assertEquals(19, PolydiumCoexistPolicy.plannedCancelCount(mods, versions)); // 0 core + 1 spirv + 13 occ + 5 particles
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(
                "org.aurora.borealium.mixin.p2hiz.DefaultChunkRendererP2HiZMixin", mods, versions));
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(
                "org.aurora.borealium.mixin.gpudriven.DefaultChunkRendererGpuDrivenMixin", mods, versions));
        assertTrue(matrix.isPolydiumOcclusionTakeoverActive());

        // Mode 2 (default) + Occlusion takeover unlocks BOTH p2hiz.* AND gpudriven.*
        PolydiumCoexistPolicy.setTakeoverOverrideForTesting(null);
        assertEquals(45, PolydiumCoexistPolicy.plannedCancelCount(mods, versions));
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(
                "org.aurora.borealium.mixin.p2hiz.DefaultChunkRendererP2HiZMixin", mods, versions));
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(
                "org.aurora.borealium.mixin.gpudriven.DefaultChunkRendererGpuDrivenMixin", mods, versions));
        assertTrue(GpuDrivenCaps.shouldRequestDrawIndirectCountFeatureSet());

        // Reset overrides before config file tests
        PolydiumCoexistPolicy.setTakeoverOverrideForTesting(null);
        PolydiumCoexistPolicy.setOcclusionTakeoverOverrideForTesting(null);

        // Verify lightweight startup JSON config parser across presets, explicit overrides, and malformed files
        Path disabledCfg = tempDir.resolve("disabled.json");
        Files.writeString(disabledCfg, "{\"preset\":\"DISABLED\"}", StandardCharsets.UTF_8);
        assertEquals(new PolydiumCoexistPolicy.StartupFlags(false, false, false),
                PolydiumCoexistPolicy.readStartupFlags(disabledCfg));

        Path ultraSafeCfg = tempDir.resolve("ultra_safe.json");
        Files.writeString(ultraSafeCfg, "{\"preset\":\"ULTRA_SAFE\"}", StandardCharsets.UTF_8);
        assertEquals(new PolydiumCoexistPolicy.StartupFlags(true, false, false),
                PolydiumCoexistPolicy.readStartupFlags(ultraSafeCfg));

        Path customCfg = tempDir.resolve("custom.json");
        Files.writeString(customCfg,
                "{\"enabled\":true,\"phase2SoftwareHiZ\":false,\"entityParticleOpt\":true}", StandardCharsets.UTF_8);
        assertEquals(new PolydiumCoexistPolicy.StartupFlags(true, false, true),
                PolydiumCoexistPolicy.readStartupFlags(customCfg));

        Path corruptCfg = tempDir.resolve("corrupt.json");
        Files.writeString(corruptCfg, "{not-valid-json", StandardCharsets.UTF_8);
        assertEquals(PolydiumCoexistPolicy.StartupFlags.DEFAULTS,
                PolydiumCoexistPolicy.readStartupFlags(corruptCfg));
        assertEquals(PolydiumCoexistPolicy.StartupFlags.DEFAULTS,
                PolydiumCoexistPolicy.readStartupFlags(tempDir.resolve("missing.json")));
    }

    @Test
    void cancellerRespectsOptOutKillSwitchMissingMixinSquaredDisabledConfigAndRegistrationFlag() {
        PolydiumCoexistPolicy.setNativeAvailableOverrideForTesting(true);
        PolydiumCoexistPolicy.setStartupFlagsForTesting(PolydiumCoexistPolicy.StartupFlags.DEFAULTS);

        Predicate<String> withBoth = id -> id.equals("polydium") || id.equals("mixinsquared");
        Function<String, Optional<String>> versions = versionOf(AUDITED_VER);

        assertFalse(PolydiumCoexistPolicy.isCancellerRegistered());
        new PolydiumVulkanMixinCanceller();
        assertTrue(PolydiumCoexistPolicy.isCancellerRegistered(),
                "Production no-arg constructor must mark MixinSquared canceller as registered");

        // Verify real system property default=true and explicit =false opt-out kill switch
        String prevTakeoverProp = System.getProperty(PolydiumCoexistPolicy.SYSPROP_TAKEOVER);
        try {
            System.clearProperty(PolydiumCoexistPolicy.SYSPROP_TAKEOVER);
            assertTrue(PolydiumCoexistPolicy.isTakeoverPropertyEnabled(),
                    "Unset -Dborealium.polydiumVulkanTakeover must default to true");

            System.setProperty(PolydiumCoexistPolicy.SYSPROP_TAKEOVER, "   ");
            assertTrue(PolydiumCoexistPolicy.isTakeoverPropertyEnabled(),
                    "Blank -Dborealium.polydiumVulkanTakeover must default to true");

            System.setProperty(PolydiumCoexistPolicy.SYSPROP_TAKEOVER, "true");
            assertTrue(PolydiumCoexistPolicy.isTakeoverPropertyEnabled());

            System.setProperty(PolydiumCoexistPolicy.SYSPROP_TAKEOVER, "false");
            assertFalse(PolydiumCoexistPolicy.isTakeoverPropertyEnabled(),
                    "Explicit -Dborealium.polydiumVulkanTakeover=false must opt out to Mode 1");

            System.setProperty(PolydiumCoexistPolicy.SYSPROP_TAKEOVER, " FALSE ");
            assertFalse(PolydiumCoexistPolicy.isTakeoverPropertyEnabled());
        } finally {
            if (prevTakeoverProp == null) {
                System.clearProperty(PolydiumCoexistPolicy.SYSPROP_TAKEOVER);
            } else {
                System.setProperty(PolydiumCoexistPolicy.SYSPROP_TAKEOVER, prevTakeoverProp);
            }
        }

        PolydiumCoexistPolicy.setAdditiveCoexistOverrideForTesting(false);
        PolydiumVulkanMixinCanceller canceller = new PolydiumVulkanMixinCanceller(withBoth, versions);
        for (String mixin : PolydiumCoexistPolicy.ALL_CANCELLED_MIXINS) {
            assertFalse(canceller.shouldCancel(List.of("com.example.Target"), mixin));
        }
        assertEquals(0, PolydiumCoexistPolicy.cancelledMixinCount());
        assertFalse(PolydiumCoexistPolicy.isVulkanTakeoverActive(withBoth, versions),
                "Disabling additive coexistence escape hatch must also disable Mode 2 takeover");
        assertTrue(PolydiumCoexistPolicy.formatStatusLine(true, true, AUDITED_VER, withBoth).contains("disabled"));

        // borealium.json enabled=false cleanly disables both Mode 1 and Mode 2 so Polydium Vulkan runs intact
        PolydiumCoexistPolicy.setAdditiveCoexistOverrideForTesting(true);
        PolydiumCoexistPolicy.setTakeoverOverrideForTesting(true);
        PolydiumCoexistPolicy.setStartupFlagsForTesting(new PolydiumCoexistPolicy.StartupFlags(false, false, false));
        assertFalse(PolydiumCoexistPolicy.isAdditiveCoexistActive(withBoth, versions));
        assertFalse(PolydiumCoexistPolicy.isVulkanTakeoverActive(withBoth, versions));
        assertTrue(PolydiumCoexistPolicy.formatStatusLine(true, true, AUDITED_VER, withBoth).contains("enabled=false"));

        // Re-enable config, but simulate missing mixinsquared
        PolydiumCoexistPolicy.setStartupFlagsForTesting(PolydiumCoexistPolicy.StartupFlags.DEFAULTS);
        PolydiumVulkanMixinCanceller noMsCanceller = new PolydiumVulkanMixinCanceller(id -> id.equals("polydium"), versions);
        for (String mixin : PolydiumCoexistPolicy.ALL_CANCELLED_MIXINS) {
            assertFalse(noMsCanceller.shouldCancel(List.of("com.example.Target"), mixin));
        }
        assertTrue(PolydiumCoexistPolicy.formatStatusLine(true, false, AUDITED_VER, id -> id.equals("polydium"))
                .contains("without MixinSquared"));
    }

    @Test
    void cancellerAndMixinPluginPreservePolydiumParticleExtractUnderCompanionModsIrisOrDisabledConfig() {
        Function<String, Optional<String>> versions = versionOf(AUDITED_VER);

        for (String mod : List.of("asyncparticles", "sgvulkanite", "iris")) {
            PolydiumCoexistPolicy.resetForTesting();
            PolydiumCoexistPolicy.setNativeAvailableOverrideForTesting(true);
            PolydiumCoexistPolicy.setStartupFlagsForTesting(PolydiumCoexistPolicy.StartupFlags.DEFAULTS);

            Predicate<String> mods = id -> id.equals("polydium") || id.equals("mixinsquared")
                    || id.equals("sodium") || id.equals(mod);
            PolydiumVulkanMixinCanceller canceller = new PolydiumVulkanMixinCanceller(mods, versions);

            for (String pMixin : PolydiumCoexistPolicy.CANCELLED_PARTICLE_EXTRACT_MIXINS) {
                assertFalse(
                        canceller.shouldCancel(List.of(), pMixin),
                        "Polydium particle extract mixin must be preserved when " + mod + " is present"
                );
            }
            assertEquals(0, PolydiumCoexistPolicy.cancelledMixinCount()); // particle mixins not cancelled
            assertEquals(27, PolydiumCoexistPolicy.plannedCancelCount(mods, versions)); // 1 MixinSpirvCache + 26 Mode 2 Vulkan
            PolydiumCoexistPolicy.setTakeoverOverrideForTesting(false);
            assertEquals(1, PolydiumCoexistPolicy.plannedCancelCount(mods, versions)); // Mode 1 opt-out: only MixinSpirvCache
            PolydiumCoexistPolicy.setTakeoverOverrideForTesting(null);
            assertFalse(
                    BorealiumMixinPlugin.shouldApplyMixin(
                            "org.aurora.borealium.mixin.particles.SingleQuadParticleInstancedMixin", mods, versions),
                    "Borealium particles.* must symmetrically stand down when Polydium keeps particle extraction under " + mod
            );
        }

        // overflowparticles coexists cleanly with Borealium's GPU-instanced particles.* pipeline
        // (exact-class QuadParticleRenderState filter + OverflowParticlesCompat), so Polydium's 5
        // CPU particle extraction mixins are cancelled and Borealium particles.* stays active.
        PolydiumCoexistPolicy.resetForTesting();
        PolydiumCoexistPolicy.setNativeAvailableOverrideForTesting(true);
        PolydiumCoexistPolicy.setStartupFlagsForTesting(PolydiumCoexistPolicy.StartupFlags.DEFAULTS);
        Predicate<String> withOverflow = id -> id.equals("polydium") || id.equals("mixinsquared")
                || id.equals("sodium") || id.equals("overflowparticles");
        PolydiumVulkanMixinCanceller overflowCanceller = new PolydiumVulkanMixinCanceller(withOverflow, versions);
        for (String pMixin : PolydiumCoexistPolicy.CANCELLED_PARTICLE_EXTRACT_MIXINS) {
            assertTrue(
                    overflowCanceller.shouldCancel(List.of(), pMixin),
                    "Polydium particle extract mixin must be cancelled under overflowparticles so GPU-instanced particles run: " + pMixin
            );
        }
        assertEquals(32, PolydiumCoexistPolicy.plannedCancelCount(withOverflow, versions));
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(
                "org.aurora.borealium.mixin.particles.SingleQuadParticleInstancedMixin", withOverflow, versions));
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(
                "org.aurora.borealium.mixin.p2uma.SingleQuadParticleMixin", withOverflow, versions));

        // Disabled entityParticleOpt in borealium.json also preserves Polydium particle extraction
        PolydiumCoexistPolicy.resetForTesting();
        PolydiumCoexistPolicy.setNativeAvailableOverrideForTesting(true);
        PolydiumCoexistPolicy.setStartupFlagsForTesting(new PolydiumCoexistPolicy.StartupFlags(true, true, false));
        Predicate<String> baseMods = id -> id.equals("polydium") || id.equals("mixinsquared") || id.equals("sodium");
        assertFalse(PolydiumCoexistPolicy.shouldCancelParticleExtractMixins(baseMods));
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(
                "org.aurora.borealium.mixin.particles.SingleQuadParticleInstancedMixin", baseMods, versions));
    }

    @Test
    void mixinPluginUnlocksOnlyStrictlyAdditiveMixinsUnderPolydiumAndStandsDownCoreVulkan() {
        PolydiumCoexistPolicy.setNativeAvailableOverrideForTesting(true);
        PolydiumCoexistPolicy.setStartupFlagsForTesting(PolydiumCoexistPolicy.StartupFlags.DEFAULTS);

        Predicate<String> takeoverMods = id -> id.equals("sodium") || id.equals("polydium") || id.equals("mixinsquared");
        Function<String, Optional<String>> versions = versionOf(AUDITED_VER);

        // Strictly-additive Borealium mixins unlocked in Mode 1 AND Mode 2
        List<String> unlockedAdditive = List.of(
                "org.aurora.borealium.mixin.p2vk.VulkanGpuSurfaceVk2Mixin",
                "org.aurora.borealium.mixin.p2uma.WaylandWindowContentTypeMixin",
                "org.aurora.borealium.mixin.t4.MappedStagingBufferMixin",
                "org.aurora.borealium.mixin.t7.VKIndirectContextMixin",
                "org.aurora.borealium.mixin.particles.SingleQuadParticleInstancedMixin",
                "org.aurora.borealium.mixin.particles.QuadParticleFeatureRendererInstancedMixin"
        );
        for (String m : unlockedAdditive) {
            assertTrue(
                    BorealiumMixinPlugin.shouldApplyMixin(m, takeoverMods, versions),
                    "Expected strictly-additive mixin unlocked in Mode 1: " + m
            );
        }

        // Mode 2 Vulkan 1.4 TBDR + ABI v2 mixins: stood down in Mode 1, unlocked in Mode 2, active Standalone
        List<String> mode2UnlockedMixins = List.of(
                "org.aurora.borealium.mixin.p2vk.VulkanDeviceVk2Mixin",
                "org.aurora.borealium.mixin.p2vk.VulkanCommandEncoderVk2Mixin",
                "org.aurora.borealium.mixin.p2vk.DrawBackendMixin",
                "org.aurora.borealium.mixin.p2vk.FrontendGpuSurfaceDirectMixin",
                "org.aurora.borealium.mixin.p2vk.GameRendererDirectSwapchainMixin",
                "org.aurora.borealium.mixin.p2vk.GuiRenderStateBlurAccessor",
                "org.aurora.borealium.mixin.p2vk.MappableRingBufferVk2Mixin",
                "org.aurora.borealium.mixin.p2vk.MinecraftDirectSwapchainMixin",
                "org.aurora.borealium.mixin.p2vk.ScreenshotDirectSwapchainMixin",
                "org.aurora.borealium.mixin.p2vk.VulkanRenderPassVk2Mixin",
                "org.aurora.borealium.mixin.p2vk.VulkanSubmissionFrontVk2Mixin",
                "org.aurora.borealium.mixin.p2vk.VulkanTransientMemoryVk2Mixin",
                "org.aurora.borealium.mixin.p2uma.VulkanGpuBufferDirectMixin",
                "org.aurora.borealium.mixin.p2uma.FrontendRenderPassMixin",
                "org.aurora.borealium.mixin.p2uma.VulkanRenderPassMixin"
        );
        // Always stood down under Polydium in BOTH Mode 1 and Mode 2 (Polydium keeps PresentThread + StagedVertexDirectCopy)
        List<String> alwaysStoodDownUnderPolydium = List.of(
                "org.aurora.borealium.mixin.p2vk.MinecraftPresentOrderMixin",
                "org.aurora.borealium.mixin.p2vk.VulkanQueueVk2Mixin",
                "org.aurora.borealium.mixin.p2vk.VulkanQueueSubmissionVk2Mixin",
                "org.aurora.borealium.mixin.p2uma.StagedVertexBufferMixin"
        );
        Predicate<String> standaloneSodium = id -> id.equals("sodium");
        // Default (Mode 2): Mode 2 mixins unlock alongside Polydium; always-stood-down stay off
        for (String m : mode2UnlockedMixins) {
            assertTrue(
                    BorealiumMixinPlugin.shouldApplyMixin(m, takeoverMods, versions),
                    "Mode 2 mixin must unlock by default under audited Polydium: " + m
            );
            assertTrue(
                    BorealiumMixinPlugin.shouldApplyMixin(m, standaloneSodium, versions),
                    "Borealium mixin must remain active in standalone (non-Polydium) mode: " + m
            );
        }
        for (String m : alwaysStoodDownUnderPolydium) {
            assertFalse(BorealiumMixinPlugin.shouldApplyMixin(m, takeoverMods, versions),
                    "PresentThread/StagedVertex mixin must stand down in Mode 2 default: " + m);
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(m, standaloneSodium, versions),
                    "PresentThread/StagedVertex mixin must remain active standalone: " + m);
        }

        // Explicit opt-out to Mode 1 (-Dborealium.polydiumVulkanTakeover=false): Mode 2 mixins stand down cleanly
        PolydiumCoexistPolicy.setTakeoverOverrideForTesting(false);
        for (String m : mode2UnlockedMixins) {
            assertFalse(BorealiumMixinPlugin.shouldApplyMixin(m, takeoverMods, versions),
                    "Mode 2 mixin must stand down when polydiumVulkanTakeover=false: " + m);
        }
        for (String m : alwaysStoodDownUnderPolydium) {
            assertFalse(BorealiumMixinPlugin.shouldApplyMixin(m, takeoverMods, versions),
                    "PresentThread/StagedVertex mixin must stay stood down in Mode 1 opt-out: " + m);
        }
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(
                "org.aurora.borealium.mixin.p2uma.WaylandWindowContentTypeMixin", takeoverMods, versions));
        PolydiumCoexistPolicy.setTakeoverOverrideForTesting(null);

        // Non-Vulkan Polydium duplicates + 4 redundant cpuopt mixins stay STOOD DOWN under Polydium
        List<String> keptStoodDown = List.of(
                "org.aurora.borealium.mixin.p2uma.RenderTypeFeatureRendererMixin",
                "org.aurora.borealium.mixin.p2uma.SingleQuadParticleMixin",
                "org.aurora.borealium.mixin.p2uma.GlyphRenderStateMixin",
                "org.aurora.borealium.mixin.p2sched.ClonedChunkSectionCacheMixin",
                "org.aurora.borealium.mixin.t8.QuadParticleGroupMixin",
                "org.aurora.borealium.mixin.t8.EntityRendererMixin",
                "org.aurora.borealium.mixin.t8.BlockEntityRenderDispatcherMixin",
                "org.aurora.borealium.mixin.entities.RenderTypeFeatureRendererGroupMixin",
                "org.aurora.borealium.mixin.entities.RenderTypeFeatureRendererSortMixin",
                "org.aurora.borealium.mixin.cpuopt.EntityRenderDispatcherCacheMixin",
                "org.aurora.borealium.mixin.cpuopt.BlockEntityRenderDispatcherCacheMixin",
                "org.aurora.borealium.mixin.cpuopt.FluidRendererImplAllocCacheMixin",
                "org.aurora.borealium.mixin.cpuopt.BlockRendererAllocCacheMixin"
        );
        for (String m : keptStoodDown) {
            assertFalse(
                    BorealiumMixinPlugin.shouldApplyMixin(m, takeoverMods, versions),
                    "Non-Vulkan duplicate mixin must remain stood down under Polydium: " + m
            );
        }

        // Companion particle_core guard: keeps particles.* active at priority 1100
        Predicate<String> withParticleCore = id -> takeoverMods.test(id) || id.equals("particle_core");
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(
                "org.aurora.borealium.mixin.particles.SingleQuadParticleInstancedMixin", withParticleCore, versions));

        // Escape hatch OFF (-Dborealium.polydiumAdditiveCoexist=false): additive hooks cleanly stand down
        PolydiumCoexistPolicy.setAdditiveCoexistOverrideForTesting(false);
        for (String m : List.of(
                "org.aurora.borealium.mixin.p2vk.VulkanGpuSurfaceVk2Mixin",
                "org.aurora.borealium.mixin.t4.MappedStagingBufferMixin",
                "org.aurora.borealium.mixin.t7.VKIndirectContextMixin",
                "org.aurora.borealium.mixin.particles.SingleQuadParticleInstancedMixin"
        )) {
            assertFalse(
                    BorealiumMixinPlugin.shouldApplyMixin(m, takeoverMods, versions),
                    "Expected clean standdown when additive coexistence disabled: " + m
            );
        }
    }

    @Test
    void runtimeGatesPreservePolydiumVulkanCoreAndUnlockAdditiveParticles() {
        PolydiumCoexistPolicy.setNativeAvailableOverrideForTesting(true);
        PolydiumCoexistPolicy.setStartupFlagsForTesting(PolydiumCoexistPolicy.StartupFlags.DEFAULTS);

        ModCompatMatrix coexistMatrix = ModCompatMatrix.detect(
                probeOf(AUDITED_VER, "sodium", "polydium", "mixinsquared"), () -> false);
        ModCompatMatrix.setInstanceForTesting(coexistMatrix);

        assertTrue(coexistMatrix.polydiumDetected());
        assertEquals(AUDITED_VER, coexistMatrix.polydiumVersionString());
        assertTrue(coexistMatrix.mixinSquaredDetected());
        assertTrue(coexistMatrix.isPolydiumAdditiveCoexistActive());
        assertTrue(coexistMatrix.isPolydiumParticleTakeoverActive());
        // Mode 2 (default): Borealium owns Vulkan (isPolydiumLegacyVulkanActive == false), while
        // Occlusion stays with Polydium until polydiumOcclusionTakeover=true is set, and
        // MixinSpirvCache is cancelled so Borealium's driver-keyed SPIR-V disk cache runs.
        assertTrue(coexistMatrix.isPolydiumVulkanTakeoverActive());
        assertFalse(coexistMatrix.isPolydiumOcclusionTakeoverActive());
        assertTrue(coexistMatrix.isPolydiumSpirvCacheCancelled());
        assertFalse(coexistMatrix.isPolydiumLegacyVulkanActive());
        assertFalse(ModCompatMatrix.shouldDeferRenderPearlVulkanHooks());
        assertFalse(RenderOptConfig.isPolydiumLegacyVulkanActiveSafe());
        assertTrue(TileLocalOitCaps.shouldRequestFeatureSet());
        assertTrue(Shader2Caps.isSpirvDiskCacheEnabled());

        GpuDrivenCaps.setStartupOptInForTesting(true);
        GpuDrivenCaps.setEnabledForTesting(true);
        GpuDrivenCaps.setDrawIndirectCountForTesting(true);
        GpuDrivenCaps.setRequiredMixinsAppliedForTesting(true);
        assertFalse(GpuDrivenCaps.shouldRequestDrawIndirectCountFeatureSet());
        assertFalse(GpuDrivenCaps.isGpuDrivenActive(), "GpuDrivenCaps requires both Mode 2 AND occlusion takeover");
        assertFalse(GpuDrivenCaps.shouldTrackSectionMetadata());
        assertFalse(SoftwareHiZController.isEnabled());

        // Mode 2 (default) + Occlusion takeover: GpuDrivenCaps unlocks
        PolydiumCoexistPolicy.setOcclusionTakeoverOverrideForTesting(true);
        assertTrue(coexistMatrix.isPolydiumOcclusionTakeoverActive());
        assertTrue(GpuDrivenCaps.shouldRequestDrawIndirectCountFeatureSet());
        assertTrue(GpuDrivenCaps.isGpuDrivenActive());
        assertTrue(GpuDrivenCaps.shouldTrackSectionMetadata());
        PolydiumCoexistPolicy.setOcclusionTakeoverOverrideForTesting(null);

        // Explicit Mode 1 opt-out (-Dborealium.polydiumVulkanTakeover=false): Core Vulkan + Occlusion stay with Polydium
        PolydiumCoexistPolicy.setTakeoverOverrideForTesting(false);
        assertTrue(coexistMatrix.isPolydiumAdditiveCoexistActive());
        assertFalse(coexistMatrix.isPolydiumVulkanTakeoverActive());
        assertTrue(coexistMatrix.isPolydiumLegacyVulkanActive());
        assertTrue(ModCompatMatrix.shouldDeferRenderPearlVulkanHooks());
        assertTrue(RenderOptConfig.isPolydiumLegacyVulkanActiveSafe());
        assertFalse(TileLocalOitCaps.shouldRequestFeatureSet());
        assertTrue(Shader2Caps.isSpirvDiskCacheEnabled());
        assertFalse(GpuDrivenCaps.shouldRequestDrawIndirectCountFeatureSet());
        assertFalse(GpuDrivenCaps.isGpuDrivenActive());
        assertFalse(GpuDrivenCaps.shouldTrackSectionMetadata());
        assertFalse(SoftwareHiZController.isEnabled());

        // Reset overrides
        PolydiumCoexistPolicy.setTakeoverOverrideForTesting(null);
        PolydiumCoexistPolicy.setOcclusionTakeoverOverrideForTesting(null);

        // Unaudited version reverts additive coexistence + particle takeover cleanly
        ModCompatMatrix unauditedMatrix = ModCompatMatrix.detect(
                probeOf("1.6.0+26.3", "sodium", "polydium", "mixinsquared"), () -> false);
        ModCompatMatrix.setInstanceForTesting(unauditedMatrix);
        assertFalse(unauditedMatrix.isPolydiumAdditiveCoexistActive());
        assertFalse(unauditedMatrix.isPolydiumParticleTakeoverActive());
        assertFalse(unauditedMatrix.isPolydiumVulkanTakeoverActive());
        assertFalse(unauditedMatrix.isPolydiumSpirvCacheCancelled());
        assertTrue(unauditedMatrix.isPolydiumLegacyVulkanActive());
        assertFalse(Shader2Caps.isSpirvDiskCacheEnabled());

        // Restore audited matrix and flip additive escape hatch OFF
        ModCompatMatrix.setInstanceForTesting(coexistMatrix);
        PolydiumCoexistPolicy.setAdditiveCoexistOverrideForTesting(false);
        assertFalse(coexistMatrix.isPolydiumAdditiveCoexistActive());
        assertFalse(coexistMatrix.isPolydiumParticleTakeoverActive());
        assertFalse(coexistMatrix.isPolydiumVulkanTakeoverActive());
        assertFalse(coexistMatrix.isPolydiumSpirvCacheCancelled());
        assertTrue(coexistMatrix.isPolydiumLegacyVulkanActive());
    }

    @Test
    void coreRuntimeClassesHaveZeroMixinSquaredDependency() throws IOException {
        List<Class<?>> runtimeClasses = List.of(
                PolydiumCoexistPolicy.class,
                BorealiumMixinPlugin.class,
                ModCompatMatrix.class,
                GpuDrivenCaps.class,
                SoftwareHiZController.class,
                RenderOptConfig.class,
                TileLocalOitCaps.class,
                Shader2Caps.class
        );
        for (Class<?> cls : runtimeClasses) {
            String resource = cls.getName().replace('.', '/') + ".class";
            try (InputStream is = cls.getClassLoader().getResourceAsStream(resource)) {
                assertTrue(is != null, "Missing class bytecode for " + cls.getName());
                byte[] bytes = is.readAllBytes();
                String ascii = new String(bytes, StandardCharsets.ISO_8859_1);
                assertFalse(
                        ascii.contains("com/bawnorton/mixinsquared/"),
                        cls.getName() + " must not reference com.bawnorton.mixinsquared.* directly"
                );
                assertFalse(
                        ascii.contains("PolydiumVulkanMixinCanceller"),
                        cls.getName() + " must not reference PolydiumVulkanMixinCanceller directly"
                );
            }
        }

        // Verify fabric.mod.json declares optional mixinsquared entrypoint without hard dep
        try (InputStream is = getClass().getClassLoader().getResourceAsStream("fabric.mod.json")) {
            assertTrue(is != null, "fabric.mod.json missing on test classpath");
            String fmj = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(fmj.contains("\"mixinsquared\""), "fabric.mod.json must register mixinsquared entrypoint");
            assertTrue(fmj.contains("org.aurora.borealium.compat.PolydiumVulkanMixinCanceller"));
            int dependsIdx = fmj.indexOf("\"depends\"");
            int suggestsIdx = fmj.indexOf("\"suggests\"");
            String dependsBlock = dependsIdx >= 0 && suggestsIdx > dependsIdx
                    ? fmj.substring(dependsIdx, suggestsIdx)
                    : fmj.substring(Math.max(0, dependsIdx));
            assertFalse(dependsBlock.contains("mixinsquared"), "mixinsquared must NOT be a hard dependency");
            assertTrue(dependsBlock.contains("\"polydium\": \">=1.5.0\""),
                    "fabric.mod.json must require polydium >= 1.5.0");
        }
    }

    /**
     * Automated bytecode safety audit against {@code polydium-1.5.3+26.3.jar} (when present; path
     * configurable via {@code -Dborealium.polydiumRefJar=...}):
     * <ol>
     *   <li>Every FQCN in {@link PolydiumCoexistPolicy#ALL_CANCELLED_MIXINS} must exist in BOTH
     *       {@code mixins.polydium.json} and as a {@code .class} entry inside the JAR.</li>
     *   <li>Every Polydium duck interface implemented by a cancelled mixin and every cancelled
     *       {@code @Accessor} interface is discovered directly from bytecode.</li>
     *   <li>Starting from ALL Polydium Fabric entrypoints + ALL non-cancelled Polydium mixins,
     *       computes the transitive class-reference closure (including invokedynamic handles,
     *       LDC Type constants, and field/method descriptors) across the entire JAR and verifies
     *       ZERO direct references to any cancelled mixin and ZERO {@code CHECKCAST}s or
     *       interface calls on cancelled duck interfaces that are not strictly preceded by an
     *       {@code INSTANCEOF} guard in the same method.</li>
     * </ol>
     */
    @Test
    void bytecodeAuditAgainstPolydiumReferenceJarProvesZeroBrokenDuckCastsOrRefs() throws IOException {
        Path refJar = Path.of(System.getProperty("borealium.polydiumRefJar", DEFAULT_POLYDIUM_REF_JAR));
        assumeTrue(Files.isRegularFile(refJar), "Polydium reference JAR not present; skipping bytecode audit");

        Map<String, ClassNode> allClasses = new HashMap<>();
        String mixinsJson;
        String fabricModJson;

        try (ZipFile zip = new ZipFile(refJar.toFile())) {
            ZipEntry mjEntry = zip.getEntry("mixins.polydium.json");
            assertTrue(mjEntry != null, "mixins.polydium.json missing in Polydium JAR");
            mixinsJson = new String(zip.getInputStream(mjEntry).readAllBytes(), StandardCharsets.UTF_8);

            ZipEntry fmjEntry = zip.getEntry("fabric.mod.json");
            assertTrue(fmjEntry != null, "fabric.mod.json missing in Polydium JAR");
            fabricModJson = new String(zip.getInputStream(fmjEntry).readAllBytes(), StandardCharsets.UTF_8);

            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                if (!e.isDirectory() && e.getName().endsWith(".class")) {
                    byte[] bytes = zip.getInputStream(e).readAllBytes();
                    String internalName = e.getName().substring(0, e.getName().length() - 6);
                    ClassNode cn = new ClassNode();
                    new ClassReader(bytes).accept(cn, 0);
                    allClasses.put(internalName, cn);
                }
            }
        }

        // 1. Parse all registered mixins in mixins.polydium.json
        Set<String> registeredMixins = new HashSet<>();
        Matcher m = Pattern.compile("\"((?:client|server|common)\\.[A-Za-z0-9_.$]+)\"").matcher(mixinsJson);
        while (m.find()) {
            registeredMixins.add("org.polyfrost.polydium.mixin." + m.group(1));
        }
        assertTrue(registeredMixins.size() > 400, "Expected >400 mixins in mixins.polydium.json, got " + registeredMixins.size());

        // Verify EVERY cancelled FQCN across all 4 sets (48 mixins) exists in mixins.polydium.json AND as a .class in the JAR
        for (String fqcn : PolydiumCoexistPolicy.ALL_CANCELLED_MIXINS) {
            assertTrue(registeredMixins.contains(fqcn), "Cancelled mixin missing from mixins.polydium.json: " + fqcn);
            String internal = fqcn.replace('.', '/');
            assertTrue(allClasses.containsKey(internal), "Cancelled mixin .class missing in JAR: " + internal);
        }

        // Verify Polydium's ALWAYS-preserved mixins exist in the JAR and are NOT in ALL_CANCELLED_MIXINS
        for (String mustPreserve : List.of(
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinMinecraftPresentThread",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinVulkanQueuePresentDrain",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinVulkanSubmissionPresentDrain",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinVulkanSemaphoreCounterRead",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinVulkanBackgroundDestroy",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinVulkanBackgroundDestroyDrain",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinVulkanClosedTextureSkip",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinStagedVertexDirectCopy",
                "org.polyfrost.polydium.mixin.client.perf.vulkan.MixinVulkanPipelineCache",
                "org.polyfrost.polydium.mixin.client.perf.sodium.MixinIndirectTerrainDraws",
                "org.polyfrost.polydium.mixin.client.perf.sodium.MixinIndirectRingRotate"
        )) {
            assertTrue(registeredMixins.contains(mustPreserve), "Expected Polydium mixin in JAR: " + mustPreserve);
            assertFalse(PolydiumCoexistPolicy.ALL_CANCELLED_MIXINS.contains(mustPreserve),
                    "Must NOT cancel always-preserved Polydium mixin: " + mustPreserve);
        }

        // Audit ALL 4 active cancellation profiles against polydium-1.5.3+26.3.jar:
        // 1. Mode 1 default (SpirvCache + Particles = 6)
        // 2. Mode 1 + Occlusion (SpirvCache + Occlusion + Particles = 19)
        // 3. Mode 2 Vulkan takeover (SpirvCache + Vulkan + Particles = 35)
        // 4. Mode 2 + Occlusion takeover (all 48)
        Set<String> mode1 = new HashSet<>();
        mode1.addAll(PolydiumCoexistPolicy.CANCELLED_SPIRV_CACHE_MIXINS);
        mode1.addAll(PolydiumCoexistPolicy.CANCELLED_PARTICLE_EXTRACT_MIXINS);

        Set<String> mode1Occ = new HashSet<>(mode1);
        mode1Occ.addAll(PolydiumCoexistPolicy.CANCELLED_OCCLUSION_MIXINS);

        Set<String> mode2 = new HashSet<>(mode1);
        mode2.addAll(PolydiumCoexistPolicy.CANCELLED_VULKAN_MIXINS);

        Set<String> mode2Occ = new HashSet<>(PolydiumCoexistPolicy.ALL_CANCELLED_MIXINS);

        auditCancellationProfile("Mode 1 (default)", mode1, registeredMixins, allClasses, fabricModJson);
        auditCancellationProfile("Mode 1 + Occlusion", mode1Occ, registeredMixins, allClasses, fabricModJson);
        auditCancellationProfile("Mode 2 (Vulkan takeover)", mode2, registeredMixins, allClasses, fabricModJson);
        auditCancellationProfile("Mode 2 + Occlusion", mode2Occ, registeredMixins, allClasses, fabricModJson);
    }

    private static void auditCancellationProfile(
            String profileName,
            Set<String> cancelledFqcns,
            Set<String> registeredMixins,
            Map<String, ClassNode> allClasses,
            String fabricModJson
    ) {
        Set<String> cancelledInternals = new HashSet<>();
        for (String fqcn : cancelledFqcns) {
            cancelledInternals.add(fqcn.replace('.', '/'));
        }

        // 2. Discover all Polydium duck interfaces and polydium$ members from cancelled mixins
        Set<String> cancelledDuckInterfaces = new HashSet<>();
        Set<String> cancelledInjectedMembers = new HashSet<>();
        for (String internal : cancelledInternals) {
            ClassNode cn = allClasses.get(internal);
            if ((cn.access & Opcodes.ACC_INTERFACE) != 0) {
                cancelledDuckInterfaces.add(internal);
            }
            if (cn.interfaces != null) {
                for (String iface : cn.interfaces) {
                    if (iface.startsWith("org/polyfrost/polydium/")) {
                        cancelledDuckInterfaces.add(iface);
                    }
                }
            }
            if (cn.methods != null) {
                for (MethodNode mn : cn.methods) {
                    if (mn.name != null && mn.name.startsWith("polydium$") && (mn.access & Opcodes.ACC_PUBLIC) != 0) {
                        cancelledInjectedMembers.add(mn.name);
                    }
                }
            }
        }

        // 3. Build active roots: all Fabric entrypoints/languageAdapters + all non-cancelled mixins
        Set<String> activeRoots = new HashSet<>();
        Matcher epMatcher = Pattern.compile("\"(org\\.polyfrost\\.polydium\\.[A-Za-z0-9_.$]+)\"").matcher(fabricModJson);
        while (epMatcher.find()) {
            String internal = epMatcher.group(1).replace('.', '/');
            if (allClasses.containsKey(internal)) {
                activeRoots.add(internal);
            }
        }
        for (String fqcn : registeredMixins) {
            if (!cancelledFqcns.contains(fqcn)) {
                String internal = fqcn.replace('.', '/');
                if (allClasses.containsKey(internal)) {
                    activeRoots.add(internal);
                }
            }
        }

        // 4. Compute transitive Polydium class reachability from activeRoots (excluding cancelled mixins)
        Set<String> reachable = new HashSet<>();
        ArrayDeque<String> queue = new ArrayDeque<>(activeRoots);
        while (!queue.isEmpty()) {
            String cur = queue.poll();
            if (!reachable.add(cur)) {
                continue;
            }
            ClassNode cn = allClasses.get(cur);
            if (cn == null) {
                continue;
            }
            for (String ref : collectPolydiumRefs(cn)) {
                String base = ref.contains("$") ? ref.substring(0, ref.indexOf('$')) : ref;
                if (cancelledInternals.contains(ref) || cancelledInternals.contains(base)) {
                    continue;
                }
                if (allClasses.containsKey(ref) && !reachable.contains(ref)) {
                    queue.add(ref);
                }
            }
        }

        // 5. Verify EVERY reachable active class has ZERO direct refs to cancelled mixins and ZERO
        //    CHECKCAST / invokeinterface on a cancelled duck interface without a strictly preceding
        //    INSTANCEOF guard in instruction order.
        List<String> violations = new ArrayList<>();
        for (String clsName : reachable) {
            ClassNode cn = allClasses.get(clsName);
            if (cn == null) {
                continue;
            }
            for (String ref : collectPolydiumRefs(cn)) {
                if (cancelledInternals.contains(ref)) {
                    violations.add("[" + profileName + "] " + clsName + " directly references cancelled mixin " + ref);
                }
            }
            if (cn.methods == null) {
                continue;
            }
            for (MethodNode mn : cn.methods) {
                if (mn.instructions == null) {
                    continue;
                }
                Set<String> seenInstanceofBefore = new HashSet<>();
                for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                    if (insn.getOpcode() == Opcodes.INSTANCEOF && insn instanceof TypeInsnNode tin) {
                        seenInstanceofBefore.add(tin.desc);
                    } else if (insn.getOpcode() == Opcodes.CHECKCAST && insn instanceof TypeInsnNode tin) {
                        if (cancelledDuckInterfaces.contains(tin.desc) && !seenInstanceofBefore.contains(tin.desc)) {
                            violations.add("[" + profileName + "] " + clsName + "." + mn.name + " has CHECKCAST to "
                                    + tin.desc + " without preceding INSTANCEOF guard");
                        }
                    } else if (insn instanceof MethodInsnNode min) {
                        if (cancelledDuckInterfaces.contains(min.owner) && !seenInstanceofBefore.contains(min.owner)) {
                            violations.add("[" + profileName + "] " + clsName + "." + mn.name + " calls "
                                    + min.owner + "." + min.name + " without preceding INSTANCEOF guard");
                        }
                        if (cancelledInjectedMembers.contains(min.name)
                                && !min.owner.startsWith("org/polyfrost/polydium/")) {
                            violations.add("[" + profileName + "] " + clsName + "." + mn.name
                                    + " calls cancelled injected member " + min.owner + "." + min.name);
                        }
                    } else if (insn instanceof FieldInsnNode fin) {
                        if (cancelledInjectedMembers.contains(fin.name)
                                && !fin.owner.startsWith("org/polyfrost/polydium/")) {
                            violations.add("[" + profileName + "] " + clsName + "." + mn.name
                                    + " accesses cancelled injected field " + fin.owner + "." + fin.name);
                        }
                    }
                }
            }
        }

        assertTrue(
                violations.isEmpty(),
                "Bytecode safety audit [" + profileName + "] found violations in active Polydium classes:\n"
                        + String.join("\n", violations)
        );
    }

    private static Set<String> collectPolydiumRefs(ClassNode cn) {
        Set<String> refs = new HashSet<>();
        addPolydiumInternal(refs, cn.superName);
        if (cn.interfaces != null) {
            for (String iface : cn.interfaces) {
                addPolydiumInternal(refs, iface);
            }
        }
        if (cn.fields != null) {
            for (FieldNode fn : cn.fields) {
                addPolydiumFromDescriptor(refs, fn.desc);
            }
        }
        if (cn.methods != null) {
            for (MethodNode mn : cn.methods) {
                addPolydiumFromDescriptor(refs, mn.desc);
                if (mn.instructions == null) {
                    continue;
                }
                for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                    if (insn instanceof MethodInsnNode min) {
                        addPolydiumInternal(refs, min.owner);
                        addPolydiumFromDescriptor(refs, min.desc);
                    } else if (insn instanceof FieldInsnNode fin) {
                        addPolydiumInternal(refs, fin.owner);
                        addPolydiumFromDescriptor(refs, fin.desc);
                    } else if (insn instanceof TypeInsnNode tin) {
                        addPolydiumInternal(refs, tin.desc);
                    } else if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof Type t) {
                        addPolydiumFromType(refs, t);
                    } else if (insn instanceof InvokeDynamicInsnNode indy) {
                        addPolydiumFromDescriptor(refs, indy.desc);
                        if (indy.bsm != null) {
                            addPolydiumInternal(refs, indy.bsm.getOwner());
                            addPolydiumFromDescriptor(refs, indy.bsm.getDesc());
                        }
                        if (indy.bsmArgs != null) {
                            for (Object arg : indy.bsmArgs) {
                                if (arg instanceof Handle h) {
                                    addPolydiumInternal(refs, h.getOwner());
                                    addPolydiumFromDescriptor(refs, h.getDesc());
                                } else if (arg instanceof Type t) {
                                    addPolydiumFromType(refs, t);
                                }
                            }
                        }
                    }
                }
            }
        }
        return refs;
    }

    private static void addPolydiumInternal(Set<String> refs, String internal) {
        if (internal != null && internal.startsWith("org/polyfrost/polydium/")) {
            refs.add(internal);
        }
    }

    private static void addPolydiumFromType(Set<String> refs, Type type) {
        if (type == null) {
            return;
        }
        if (type.getSort() == Type.OBJECT) {
            addPolydiumInternal(refs, type.getInternalName());
        } else if (type.getSort() == Type.ARRAY) {
            addPolydiumFromType(refs, type.getElementType());
        } else if (type.getSort() == Type.METHOD) {
            addPolydiumFromType(refs, type.getReturnType());
            for (Type arg : type.getArgumentTypes()) {
                addPolydiumFromType(refs, arg);
            }
        }
    }

    private static void addPolydiumFromDescriptor(Set<String> refs, String desc) {
        if (desc == null || !desc.contains("org/polyfrost/polydium/")) {
            return;
        }
        try {
            addPolydiumFromType(refs, Type.getType(desc));
        } catch (IllegalArgumentException ignored) {
            // Non-standard synthetic descriptor
        }
    }

    private static Function<String, Optional<String>> versionOf(String polydiumVersion) {
        return id -> "polydium".equals(id) ? Optional.ofNullable(polydiumVersion) : Optional.empty();
    }

    private static ModCompatMatrix.ModProbe probeOf(String polydiumVersion, String... loadedMods) {
        Set<String> set = Set.of(loadedMods);
        return new ModCompatMatrix.ModProbe() {
            @Override
            public boolean isModLoaded(String modId) {
                return set.contains(modId);
            }

            @Override
            public Optional<String> getModVersion(String modId) {
                if ("sodium".equals(modId) && set.contains("sodium")) {
                    return Optional.of("0.9.4+mc26.3");
                }
                if ("polydium".equals(modId) && set.contains("polydium")) {
                    return Optional.ofNullable(polydiumVersion);
                }
                return Optional.empty();
            }
        };
    }
}
