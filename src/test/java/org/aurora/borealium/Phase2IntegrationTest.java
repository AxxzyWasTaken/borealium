package org.aurora.borealium;

import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumNative;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.bench.BorealiumBenchmark;
import org.aurora.borealium.compat.ModCompatMatrix;
import org.aurora.borealium.config.BorealiumConfig;
import org.aurora.borealium.config.BorealiumPreset;
import org.aurora.borealium.cull.BorealiumCullHooks;
import org.aurora.borealium.hiz2.SectionOccluderRegistry;
import org.aurora.borealium.hiz2.SoftwareHiZController;
import org.aurora.borealium.mesh.SectionBoundsRegistry;
import org.aurora.borealium.sched2.ClusterThreadScheduler;
import org.aurora.borealium.shader2.Shader2Caps;
import org.aurora.borealium.uma2.UmaHardwareGate;
import org.aurora.borealium.vk2.VulkanFastPathConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies cross-wave Phase 2 integration invariants:
 * A/B/B/A gating of all Phase 2 waves, /borealium isolate for p2vk/p2uma/p2sched/p2hiz,
 * BALANCED preset E-core Software Hi-Z with legacy GPU Hi-Z off, world-unload cleanup,
 * and greedy_meshing deferral.
 */
class Phase2IntegrationTest {
    private BorealiumConfigView originalConfig;

    @BeforeAll
    static void loadNative() {
        assertTrue(BorealiumNative.ensureLoaded(), "libborealium_native.so must load cleanly");
    }

    @BeforeEach
    void setUp() {
        originalConfig = BorealiumServices.config();
        VulkanFastPathConfig.resetDefaults();
        Shader2Caps.resetForTesting();
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
        BorealiumBenchmark.INSTANCE.resetForTests();
        ModCompatMatrix.setInstanceForTesting(null);
    }

    @AfterEach
    void tearDown() {
        BorealiumBenchmark.INSTANCE.resetForTests();
        ModCompatMatrix.setInstanceForTesting(null);
        SectionBoundsRegistry.INSTANCE.clear();
        SectionOccluderRegistry.INSTANCE.clear();
        VulkanFastPathConfig.resetDefaults();
        Shader2Caps.resetForTesting();
        BorealiumServices.setConfig(originalConfig);
    }

    @Test
    void benchmarkOffAndIsolateOffDisableAllPhase2Waves() {
        BorealiumBenchmark bench = new BorealiumBenchmark();
        Shader2Caps.setShaderFloat16ForTesting(true);

        assertTrue(BorealiumServices.isActive());
        assertTrue(VulkanFastPathConfig.enabled);
        assertTrue(UmaHardwareGate.isPhase2UmaActive());
        assertTrue(ClusterThreadScheduler.isEnabled());
        assertTrue(SoftwareHiZController.isEnabled());
        assertTrue(Shader2Caps.isPhase2ShaderActive());
        assertTrue(Shader2Caps.isOitOptimizationEnabled());
        assertTrue(Shader2Caps.isNonTerrainOptimizationEnabled());
        assertTrue(Shader2Caps.isExplicitFloat16Active());
        assertTrue(Shader2Caps.isShadercOptEnabled(), "shaderc -O defaults ON with driver-keyed SPIR-V disk cache");
        assertTrue(Shader2Caps.isSpirvDiskCacheEnabled());

        assertTrue(bench.isolateTrack("off", null));
        assertFalse(BorealiumServices.isActive());
        assertEquals(0, BorealiumServices.featureBits & (
                BorealiumServices.BIT_P2_VULKAN
                        | BorealiumServices.BIT_P2_UMA
                        | BorealiumServices.BIT_P2_SCHED
                        | BorealiumServices.BIT_P2_HIZ
                        | BorealiumServices.BIT_P2_SHADER));
        assertFalse(VulkanFastPathConfig.enabled, "p2vk must turn OFF when Borealium is disabled");
        assertFalse(UmaHardwareGate.isPhase2UmaActive(), "p2uma must turn OFF when Borealium is disabled");
        assertFalse(ClusterThreadScheduler.isEnabled(), "p2sched must turn OFF when Borealium is disabled");
        assertFalse(SoftwareHiZController.isEnabled(), "p2hiz must turn OFF when Borealium is disabled");
        assertFalse(Shader2Caps.isPhase2ShaderActive(), "p2shader must turn OFF when Borealium is disabled");
        assertFalse(Shader2Caps.isOitOptimizationEnabled());
        assertFalse(Shader2Caps.isNonTerrainOptimizationEnabled());
        assertFalse(Shader2Caps.isExplicitFloat16Active());
        assertFalse(Shader2Caps.isShadercOptEnabled());
        assertFalse(Shader2Caps.isSpirvDiskCacheEnabled());

        assertTrue(bench.isolateTrack("reset", null));
        assertTrue(BorealiumServices.isActive());
        assertTrue(VulkanFastPathConfig.enabled);
        assertTrue(UmaHardwareGate.isPhase2UmaActive());
        assertTrue(ClusterThreadScheduler.isEnabled());
        assertTrue(SoftwareHiZController.isEnabled());
        assertTrue(Shader2Caps.isPhase2ShaderActive());
        assertTrue(Shader2Caps.isExplicitFloat16Active());
    }

    @Test
    void isolateSupportsAllPhase2WavesIndividually() {
        BorealiumBenchmark bench = new BorealiumBenchmark();
        Shader2Caps.setShaderFloat16ForTesting(true);

        assertTrue(bench.isolateTrack("p2vk", null));
        assertEquals(BorealiumBenchmark.Track.P2VK, bench.activeIsolatedTrack());
        assertTrue(VulkanFastPathConfig.enabled);
        assertTrue(BorealiumServices.hasFeature(BorealiumServices.BIT_P2_VULKAN));
        assertFalse(UmaHardwareGate.isPhase2UmaActive());
        assertFalse(ClusterThreadScheduler.isEnabled());
        assertFalse(SoftwareHiZController.isEnabled());
        assertFalse(Shader2Caps.isPhase2ShaderActive());
        assertFalse(BorealiumServices.config().tbdrShaderOpt());

        assertTrue(bench.isolateTrack("p2uma", null));
        assertEquals(BorealiumBenchmark.Track.P2UMA, bench.activeIsolatedTrack());
        assertFalse(VulkanFastPathConfig.enabled);
        assertTrue(UmaHardwareGate.isPhase2UmaActive());
        assertFalse(ClusterThreadScheduler.isEnabled());
        assertFalse(SoftwareHiZController.isEnabled());
        assertFalse(Shader2Caps.isPhase2ShaderActive());

        assertTrue(bench.isolateTrack("p2sched", null));
        assertEquals(BorealiumBenchmark.Track.P2SCHED, bench.activeIsolatedTrack());
        assertFalse(VulkanFastPathConfig.enabled);
        assertFalse(UmaHardwareGate.isPhase2UmaActive());
        assertTrue(ClusterThreadScheduler.isEnabled());
        assertFalse(SoftwareHiZController.isEnabled());
        assertFalse(Shader2Caps.isPhase2ShaderActive());

        assertTrue(bench.isolateTrack("p2hiz", null));
        assertEquals(BorealiumBenchmark.Track.P2HIZ, bench.activeIsolatedTrack());
        assertFalse(VulkanFastPathConfig.enabled);
        assertFalse(UmaHardwareGate.isPhase2UmaActive());
        assertFalse(ClusterThreadScheduler.isEnabled());
        assertTrue(SoftwareHiZController.isEnabled());
        assertFalse(Shader2Caps.isPhase2ShaderActive());
        assertFalse(BorealiumServices.config().vulkanHiZCulling());

        assertTrue(bench.isolateTrack("p2shader", null));
        assertEquals(BorealiumBenchmark.Track.P2SHADER, bench.activeIsolatedTrack());
        assertFalse(VulkanFastPathConfig.enabled);
        assertFalse(UmaHardwareGate.isPhase2UmaActive());
        assertFalse(ClusterThreadScheduler.isEnabled());
        assertFalse(SoftwareHiZController.isEnabled());
        assertTrue(BorealiumServices.hasFeature(BorealiumServices.BIT_P2_SHADER));
        assertTrue(Shader2Caps.isPhase2ShaderActive());
        assertTrue(Shader2Caps.isOitOptimizationEnabled());
        assertTrue(Shader2Caps.isNonTerrainOptimizationEnabled());
        assertTrue(Shader2Caps.isExplicitFloat16Active());
        assertTrue(Shader2Caps.isShadercOptEnabled());
        assertTrue(Shader2Caps.isSpirvDiskCacheEnabled());
        assertFalse(BorealiumServices.config().tbdrShaderOpt());

        // Isolating a Phase 1 track turns off all Phase 2 waves
        assertTrue(bench.isolateTrack("t5", null));
        assertFalse(VulkanFastPathConfig.enabled);
        assertFalse(UmaHardwareGate.isPhase2UmaActive());
        assertFalse(ClusterThreadScheduler.isEnabled());
        assertFalse(SoftwareHiZController.isEnabled());
        assertFalse(Shader2Caps.isPhase2ShaderActive());
        assertTrue(BorealiumServices.config().frontToBackSorting());

        // Isolating T2 turns off p2shader while enabling T2
        assertTrue(bench.isolateTrack("t2", null));
        assertTrue(BorealiumServices.config().tbdrShaderOpt());
        assertFalse(Shader2Caps.isPhase2ShaderActive());
        assertFalse(Shader2Caps.isOitOptimizationEnabled());
    }

    @Test
    void balancedPresetKeepsLegacyGpuHiZOffWhileEnablingECoreSoftwareHiZ() {
        BorealiumConfig balanced = new BorealiumConfig();
        balanced.applyPreset(BorealiumPreset.BALANCED);
        BorealiumServices.setConfig(balanced);

        assertFalse(balanced.vulkanHiZCulling(), "Legacy vk_hiz.c GPU Hi-Z must stay OFF in BALANCED");
        assertTrue(SoftwareHiZController.isEnabled(), "E-core Software Hi-Z must be active in BALANCED");

        // World unload clears both tight bounds and occluder registries
        SectionBoundsRegistry.INSTANCE.put(1L, 0f, 0f, 0f, 16f, 16f, 16f);
        long[] solid = new long[64];
        Arrays.fill(solid, -1L);
        SectionOccluderRegistry.INSTANCE.extractAndPut(1, 2, 3, solid, 4096);
        assertTrue(SectionBoundsRegistry.INSTANCE.size() > 0);
        assertTrue(SectionOccluderRegistry.INSTANCE.size() > 0);

        BorealiumCullHooks.onWorldUnload();
        assertEquals(0, SectionBoundsRegistry.INSTANCE.size());
        assertEquals(0, SectionOccluderRegistry.INSTANCE.size());
    }

    @Test
    void greedyMeshingDeferralHelperReflectsModCompatMatrix() {
        Set<String> modsWithGreedy = Set.of("sodium", "greedy_meshing", "sgvulkanite", "blindspot");
        ModCompatMatrix matrix = ModCompatMatrix.detect(new ModCompatMatrix.ModProbe() {
            @Override public boolean isModLoaded(String modId) { return modsWithGreedy.contains(modId); }
            @Override public Optional<String> getModVersion(String modId) {
                return "sodium".equals(modId) ? Optional.of("0.9.4+mc26.3") : Optional.empty();
            }
        }, () -> false);
        ModCompatMatrix.setInstanceForTesting(matrix);

        assertTrue(ModCompatMatrix.shouldDeferGreedyMerge());
        assertTrue(ModCompatMatrix.shouldDeferGreedyMergeSafe());
        assertTrue(ModCompatMatrix.hasShaderDiscardMod());
        assertTrue(ModCompatMatrix.hasBlindspot());
    }

    @Test
    void abbaBenchmarkPhasesAndConfigPresetsGatePhase2ShaderCleanly(@TempDir Path tempDir) {
        BorealiumConfig cfg = new BorealiumConfig();
        assertTrue(cfg.phase2ShaderOpt(), "BALANCED enables phase2ShaderOpt");
        cfg.applyPreset(BorealiumPreset.MAX_FPS);
        assertTrue(cfg.phase2ShaderOpt(), "MAX_FPS enables phase2ShaderOpt");
        cfg.applyPreset(BorealiumPreset.ULTRA_SAFE);
        assertFalse(cfg.phase2ShaderOpt(), "ULTRA_SAFE disables phase2ShaderOpt");
        cfg.applyPreset(BorealiumPreset.DISABLED);
        assertFalse(cfg.phase2ShaderOpt(), "DISABLED disables phase2ShaderOpt");

        cfg.applyPreset(BorealiumPreset.BALANCED);
        BorealiumConfig restored = BorealiumConfig.fromJson(cfg.toJson());
        assertTrue(restored.phase2ShaderOpt());
        cfg.setPhase2ShaderOpt(false);
        assertFalse(BorealiumConfig.fromJson(cfg.toJson()).phase2ShaderOpt());
        cfg.setPhase2ShaderOpt(true);
        BorealiumServices.setConfig(cfg);
        Shader2Caps.setShaderFloat16ForTesting(true);

        BorealiumBenchmark bench = new BorealiumBenchmark();
        long t = 1_000_000_000L;
        assertTrue(bench.startBenchmark(tempDir, null, 100L, 100L, 0, t));
        assertEquals(BorealiumBenchmark.Phase.WARMUP, bench.currentPhase());
        assertTrue(BorealiumServices.hasFeature(BorealiumServices.BIT_P2_SHADER));

        // Advance WARMUP -> A1 (ON)
        t += 100L;
        bench.onFrameDurationNs(5_000_000L, t);
        assertEquals(BorealiumBenchmark.Phase.PHASE_A1, bench.currentPhase());
        assertTrue(BorealiumServices.hasFeature(BorealiumServices.BIT_P2_SHADER));
        assertTrue(Shader2Caps.isOitOptimizationEnabled());
        assertTrue(Shader2Caps.isShadercOptEnabled());
        Shader2Caps.setShadercOptEnabled(false);
        assertFalse(Shader2Caps.isShadercOptEnabled());
        Shader2Caps.setShadercOptEnabled(true);
        assertTrue(Shader2Caps.isShadercOptEnabled());

        // Advance A1 -> B1 (Baseline OFF)
        t += 100L;
        bench.onFrameDurationNs(5_000_000L, t);
        assertEquals(BorealiumBenchmark.Phase.PHASE_B1, bench.currentPhase());
        assertFalse(BorealiumServices.hasFeature(BorealiumServices.BIT_P2_SHADER));
        assertFalse(Shader2Caps.isOitOptimizationEnabled());
        assertFalse(Shader2Caps.isNonTerrainOptimizationEnabled());
        assertFalse(Shader2Caps.isExplicitFloat16Active());
        assertFalse(Shader2Caps.isShadercOptEnabled());
        assertFalse(Shader2Caps.isSpirvDiskCacheEnabled());

        // Advance B1 -> B2 (Baseline OFF)
        t += 100L;
        bench.onFrameDurationNs(5_000_000L, t);
        assertEquals(BorealiumBenchmark.Phase.PHASE_B2, bench.currentPhase());
        assertFalse(BorealiumServices.hasFeature(BorealiumServices.BIT_P2_SHADER));

        // Advance B2 -> A2 (ON)
        t += 100L;
        bench.onFrameDurationNs(5_000_000L, t);
        assertEquals(BorealiumBenchmark.Phase.PHASE_A2, bench.currentPhase());
        assertTrue(BorealiumServices.hasFeature(BorealiumServices.BIT_P2_SHADER));
        assertTrue(Shader2Caps.isOitOptimizationEnabled());
        assertTrue(Shader2Caps.isExplicitFloat16Active());

        // Finish A2 -> IDLE (config restored)
        t += 100L;
        bench.onFrameDurationNs(5_000_000L, t);
        assertEquals(BorealiumBenchmark.Phase.IDLE, bench.currentPhase());
        assertTrue(BorealiumServices.hasFeature(BorealiumServices.BIT_P2_SHADER));
    }
}
