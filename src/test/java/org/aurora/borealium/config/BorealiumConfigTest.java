package org.aurora.borealium.config;

import org.aurora.borealium.BorealiumMod;
import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.bench.BorealiumBenchmark;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class BorealiumConfigTest {

    @AfterEach
    void restoreDefaultServiceConfig() {
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
    }

    @Test
    void balancedPresetInvariants() {
        BorealiumConfig cfg = new BorealiumConfig();
        assertEquals(BorealiumPreset.BALANCED, cfg.preset());
        assertTrue(cfg.enabled());
        assertTrue(cfg.tbdrShaderOpt());
        assertTrue(cfg.fastNearestSampling());
        assertTrue(cfg.fp16ShaderMath());
        assertTrue(cfg.earlyFragmentTests());
        assertTrue(cfg.neonQuadOptimizer());
        assertFalse(cfg.greedyQuadMerging(), "BALANCED must keep greedyQuadMerging OFF for resource-pack safety");
        assertTrue(cfg.umaZeroCopyStaging());
        assertEquals(64, cfg.stagingRingMiB());
        assertFalse(cfg.frontToBackSorting());
        assertFalse(cfg.tightAabbCulling());
        assertFalse(cfg.vulkanHiZCulling());
        assertTrue(cfg.indirectBatchConsolidation());
        assertTrue(cfg.pCoreThreadPinning());
        assertEquals(0, cfg.chunkBuilderThreadsOverride());
        assertTrue(cfg.entityParticleOpt());
        assertFalse(cfg.aggressiveParticleLod());
        assertTrue(cfg.f3TelemetryOverlay());
        assertTrue(cfg.phase2VulkanOpt());
        assertTrue(cfg.phase2UmaOpt());
        assertTrue(cfg.phase2SchedOpt());
        assertTrue(cfg.phase2SoftwareHiZ());
        assertTrue(cfg.phase2ShaderOpt());
        assertTrue(cfg.terrainSpirvOpt());
        assertTrue(cfg.innerLeafSolidDemotion());
        assertFalse(cfg.circularRenderDistance());
        assertTrue(cfg.nativeCommandStream());
        assertTrue(cfg.uncappedWaylandPresent());
        assertFalse(cfg.asyncSwapchainPresent(), "BALANCED keeps asyncSwapchainPresent OFF by default until proven per-platform");
        assertEquals("Borealium: ON (Balanced)", cfg.statusLabel());
    }

    @Test
    void maxFpsPresetInvariants() {
        BorealiumConfig cfg = new BorealiumConfig();
        cfg.applyPreset(BorealiumPreset.MAX_FPS);

        assertEquals(BorealiumPreset.MAX_FPS, cfg.preset());
        assertTrue(cfg.enabled());
        assertTrue(cfg.tbdrShaderOpt());
        assertTrue(cfg.fastNearestSampling());
        assertTrue(cfg.fp16ShaderMath());
        assertTrue(cfg.earlyFragmentTests());
        assertTrue(cfg.neonQuadOptimizer());
        assertTrue(cfg.greedyQuadMerging());
        assertTrue(cfg.umaZeroCopyStaging());
        assertEquals(96, cfg.stagingRingMiB());
        assertFalse(cfg.frontToBackSorting());
        assertFalse(cfg.tightAabbCulling());
        assertTrue(cfg.vulkanHiZCulling());
        assertTrue(cfg.indirectBatchConsolidation());
        assertTrue(cfg.pCoreThreadPinning());
        assertEquals(0, cfg.chunkBuilderThreadsOverride());
        assertTrue(cfg.entityParticleOpt());
        assertTrue(cfg.aggressiveParticleLod());
        assertTrue(cfg.f3TelemetryOverlay());
        assertTrue(cfg.phase2VulkanOpt());
        assertTrue(cfg.phase2UmaOpt());
        assertTrue(cfg.phase2SchedOpt());
        assertTrue(cfg.phase2SoftwareHiZ());
        assertTrue(cfg.phase2ShaderOpt());
        assertTrue(cfg.terrainSpirvOpt());
        assertTrue(cfg.innerLeafSolidDemotion());
        assertFalse(cfg.circularRenderDistance());
        assertTrue(cfg.nativeCommandStream());
        assertTrue(cfg.uncappedWaylandPresent());
        assertTrue(cfg.asyncSwapchainPresent());
        assertEquals("Borealium: ON (Max FPS)", cfg.statusLabel());
    }

    @Test
    void ultraSafePresetInvariants() {
        BorealiumConfig cfg = new BorealiumConfig();
        cfg.applyPreset(BorealiumPreset.ULTRA_SAFE);

        assertEquals(BorealiumPreset.ULTRA_SAFE, cfg.preset());
        assertTrue(cfg.enabled());
        // Zero-visual-change wins enabled:
        assertTrue(cfg.pCoreThreadPinning());
        assertTrue(cfg.umaZeroCopyStaging());
        assertEquals(64, cfg.stagingRingMiB());
        assertTrue(cfg.indirectBatchConsolidation());
        assertFalse(cfg.frontToBackSorting());
        assertTrue(cfg.earlyFragmentTests());
        // All other visual/geometry/culling transforms OFF:
        assertFalse(cfg.tbdrShaderOpt());
        assertFalse(cfg.fastNearestSampling());
        assertFalse(cfg.fp16ShaderMath());
        assertFalse(cfg.neonQuadOptimizer());
        assertFalse(cfg.greedyQuadMerging());
        assertFalse(cfg.tightAabbCulling());
        assertFalse(cfg.vulkanHiZCulling());
        assertFalse(cfg.entityParticleOpt());
        assertFalse(cfg.aggressiveParticleLod());
        assertTrue(cfg.f3TelemetryOverlay());
        assertFalse(cfg.phase2VulkanOpt());
        assertFalse(cfg.phase2UmaOpt());
        assertFalse(cfg.phase2SchedOpt());
        assertFalse(cfg.phase2SoftwareHiZ());
        assertFalse(cfg.phase2ShaderOpt());
        assertFalse(cfg.terrainSpirvOpt());
        assertFalse(cfg.innerLeafSolidDemotion());
        assertFalse(cfg.circularRenderDistance());
        assertFalse(cfg.nativeCommandStream());
        assertFalse(cfg.uncappedWaylandPresent());
        assertFalse(cfg.asyncSwapchainPresent());
        assertEquals("Borealium: ON (Ultra Safe)", cfg.statusLabel());
    }

    @Test
    void disabledPresetInvariants() {
        BorealiumConfig cfg = new BorealiumConfig();
        cfg.applyPreset(BorealiumPreset.DISABLED);

        assertEquals(BorealiumPreset.DISABLED, cfg.preset());
        assertFalse(cfg.enabled());
        assertFalse(cfg.tbdrShaderOpt());
        assertFalse(cfg.fastNearestSampling());
        assertFalse(cfg.fp16ShaderMath());
        assertFalse(cfg.earlyFragmentTests());
        assertFalse(cfg.neonQuadOptimizer());
        assertFalse(cfg.greedyQuadMerging());
        assertFalse(cfg.umaZeroCopyStaging());
        assertFalse(cfg.frontToBackSorting());
        assertFalse(cfg.tightAabbCulling());
        assertFalse(cfg.vulkanHiZCulling());
        assertFalse(cfg.indirectBatchConsolidation());
        assertFalse(cfg.pCoreThreadPinning());
        assertFalse(cfg.phase2VulkanOpt());
        assertFalse(cfg.phase2UmaOpt());
        assertFalse(cfg.phase2SchedOpt());
        assertFalse(cfg.phase2SoftwareHiZ());
        assertFalse(cfg.phase2ShaderOpt());
        assertEquals(0, cfg.chunkBuilderThreadsOverride());
        assertFalse(cfg.entityParticleOpt());
        assertFalse(cfg.aggressiveParticleLod());
        assertTrue(cfg.f3TelemetryOverlay());
        assertFalse(cfg.phase2VulkanOpt());
        assertFalse(cfg.phase2UmaOpt());
        assertFalse(cfg.phase2SchedOpt());
        assertFalse(cfg.phase2SoftwareHiZ());
        assertFalse(cfg.phase2ShaderOpt());
        assertFalse(cfg.terrainSpirvOpt());
        assertFalse(cfg.innerLeafSolidDemotion());
        assertFalse(cfg.circularRenderDistance());
        assertFalse(cfg.nativeCommandStream());
        assertFalse(cfg.uncappedWaylandPresent());
        assertFalse(cfg.asyncSwapchainPresent());
        assertEquals("Borealium: OFF (Sodium Baseline)", cfg.statusLabel());
    }

    @Test
    void jsonRoundTripPreservesAllFields() {
        BorealiumConfig original = new BorealiumConfig();
        original.applyPreset(BorealiumPreset.MAX_FPS);
        original.setGreedyQuadMerging(false);
        original.setStagingRingMiB(128);
        original.setChunkBuilderThreadsOverride(6);
        original.setF3TelemetryOverlay(false);
        original.setPhase2VulkanOpt(false);
        original.setPhase2UmaOpt(true);
        original.setPhase2SchedOpt(false);
        original.setPhase2SoftwareHiZ(false);
        original.setPhase2ShaderOpt(true);
        original.setTerrainSpirvOpt(false);
        original.setInnerLeafSolidDemotion(false);
        original.setCircularRenderDistance(true);
        original.setNativeCommandStream(false);
        original.setUncappedWaylandPresent(true);
        original.setAsyncSwapchainPresent(false);

        String json = original.toJson();
        BorealiumConfig restored = BorealiumConfig.fromJson(json);

        assertEquals(original.schemaVersion(), restored.schemaVersion());
        assertEquals(original.preset(), restored.preset());
        assertEquals(original.lastActivePreset(), restored.lastActivePreset());
        assertEquals(original.enabled(), restored.enabled());
        assertEquals(original.tbdrShaderOpt(), restored.tbdrShaderOpt());
        assertEquals(original.fastNearestSampling(), restored.fastNearestSampling());
        assertEquals(original.fp16ShaderMath(), restored.fp16ShaderMath());
        assertEquals(original.earlyFragmentTests(), restored.earlyFragmentTests());
        assertEquals(original.neonQuadOptimizer(), restored.neonQuadOptimizer());
        assertEquals(original.greedyQuadMerging(), restored.greedyQuadMerging());
        assertEquals(original.umaZeroCopyStaging(), restored.umaZeroCopyStaging());
        assertEquals(original.stagingRingMiB(), restored.stagingRingMiB());
        assertEquals(original.frontToBackSorting(), restored.frontToBackSorting());
        assertEquals(original.tightAabbCulling(), restored.tightAabbCulling());
        assertEquals(original.vulkanHiZCulling(), restored.vulkanHiZCulling());
        assertEquals(original.indirectBatchConsolidation(), restored.indirectBatchConsolidation());
        assertEquals(original.pCoreThreadPinning(), restored.pCoreThreadPinning());
        assertEquals(original.chunkBuilderThreadsOverride(), restored.chunkBuilderThreadsOverride());
        assertEquals(original.entityParticleOpt(), restored.entityParticleOpt());
        assertEquals(original.aggressiveParticleLod(), restored.aggressiveParticleLod());
        assertEquals(original.f3TelemetryOverlay(), restored.f3TelemetryOverlay());
        assertEquals(original.phase2VulkanOpt(), restored.phase2VulkanOpt());
        assertEquals(original.phase2UmaOpt(), restored.phase2UmaOpt());
        assertEquals(original.phase2SchedOpt(), restored.phase2SchedOpt());
        assertEquals(original.phase2SoftwareHiZ(), restored.phase2SoftwareHiZ());
        assertEquals(original.phase2ShaderOpt(), restored.phase2ShaderOpt());
        assertEquals(original.terrainSpirvOpt(), restored.terrainSpirvOpt());
        assertEquals(original.innerLeafSolidDemotion(), restored.innerLeafSolidDemotion());
        assertEquals(original.circularRenderDistance(), restored.circularRenderDistance());
        assertEquals(original.nativeCommandStream(), restored.nativeCommandStream());
        assertEquals(original.uncappedWaylandPresent(), restored.uncappedWaylandPresent());
        assertEquals(original.asyncSwapchainPresent(), restored.asyncSwapchainPresent());
    }

    @Test
    void atomicSaveCreatesCleanFileWithoutLeftoverTemps(@TempDir Path tempDir) throws Exception {
        Path configFile = tempDir.resolve("nested/borealium.json");
        BorealiumConfig cfg = new BorealiumConfig();
        cfg.applyPreset(BorealiumPreset.MAX_FPS);
        cfg.setStagingRingMiB(112);

        cfg.saveTo(configFile);
        assertTrue(Files.exists(configFile));

        // Overwrite atomically a second time
        cfg.setStagingRingMiB(80);
        cfg.saveTo(configFile);

        BorealiumConfig loaded = BorealiumConfig.loadFrom(configFile);
        assertEquals(BorealiumPreset.MAX_FPS, loaded.preset());
        assertEquals(80, loaded.stagingRingMiB());

        try (Stream<Path> listing = Files.list(configFile.getParent())) {
            List<Path> files = listing.toList();
            assertEquals(1, files.size(), "No temporary sibling files should remain after atomic save");
            assertEquals("borealium.json", files.get(0).getFileName().toString());
        }
    }

    @Test
    void corruptJsonGracefullyFallsBackToDefaults(@TempDir Path tempDir) throws Exception {
        List<String> corruptInputs = List.of(
                "",
                "   ",
                "{broken json",
                "null",
                "[]",
                "\"just a string\"",
                "42"
        );

        for (String raw : corruptInputs) {
            BorealiumConfig cfg = BorealiumConfig.fromJson(raw);
            assertEquals(BorealiumPreset.BALANCED, cfg.preset());
            assertTrue(cfg.enabled());
            assertEquals(64, cfg.stagingRingMiB());
            assertFalse(cfg.greedyQuadMerging());
        }

        // Also verify file-based recovery when file on disk is corrupted
        Path corruptFile = tempDir.resolve("borealium.json");
        Files.writeString(corruptFile, "{ not valid json !!!", StandardCharsets.UTF_8);
        BorealiumConfig fromDisk = BorealiumConfig.loadFrom(corruptFile);
        assertEquals(BorealiumPreset.BALANCED, fromDisk.preset());
        assertTrue(fromDisk.enabled());
    }

    @Test
    void partialAndWrongTypedJsonFieldsRecoverCleanly() {
        String partial = """
                {
                  "preset": "MAX_FPS",
                  "stagingRingMiB": "not-a-number",
                  "enabled": "not-a-boolean",
                  "greedyQuadMerging": false,
                  "unknownFutureField": 12345
                }
                """;
        BorealiumConfig cfg = BorealiumConfig.fromJson(partial);
        assertEquals(BorealiumPreset.MAX_FPS, cfg.preset());
        assertTrue(cfg.enabled(), "Invalid boolean type should keep preset default");
        assertEquals(96, cfg.stagingRingMiB(), "Invalid int type should keep MAX_FPS default 96");
        assertFalse(cfg.greedyQuadMerging(), "Valid boolean override should be honored");
        assertTrue(cfg.vulkanHiZCulling(), "Omitted fields should inherit MAX_FPS preset");
    }

    @Test
    void strictClampingEnforcedOnSettersAndJsonLoad() {
        BorealiumConfig cfg = new BorealiumConfig();
        cfg.setStagingRingMiB(-100);
        assertEquals(BorealiumConfig.MIN_STAGING_RING_MIB, cfg.stagingRingMiB());
        cfg.setStagingRingMiB(9999);
        assertEquals(BorealiumConfig.MAX_STAGING_RING_MIB, cfg.stagingRingMiB());

        cfg.setChunkBuilderThreadsOverride(-5);
        assertEquals(BorealiumConfig.MIN_CHUNK_BUILDER_THREADS, cfg.chunkBuilderThreadsOverride());
        cfg.setChunkBuilderThreadsOverride(512);
        assertEquals(BorealiumConfig.MAX_CHUNK_BUILDER_THREADS, cfg.chunkBuilderThreadsOverride());

        String outOfRangeJson = """
                {
                  "schemaVersion": -3,
                  "preset": "UNKNOWN_PRESET_NAME",
                  "stagingRingMiB": 4,
                  "chunkBuilderThreadsOverride": 99
                }
                """;
        BorealiumConfig loaded = BorealiumConfig.fromJson(outOfRangeJson);
        assertEquals(1, loaded.schemaVersion());
        assertEquals(BorealiumPreset.BALANCED, loaded.preset());
        assertEquals(BorealiumConfig.MIN_STAGING_RING_MIB, loaded.stagingRingMiB());
        assertEquals(BorealiumConfig.MAX_CHUNK_BUILDER_THREADS, loaded.chunkBuilderThreadsOverride());
    }

    @Test
    void liveToggleMasksOptimizationsAndRestoresProfile() {
        BorealiumConfig cfg = new BorealiumConfig();
        cfg.applyPreset(BorealiumPreset.MAX_FPS);
        cfg.setChunkBuilderThreadsOverride(8);

        // Toggle OFF -> instant vanilla-Sodium passthrough
        assertFalse(cfg.toggleEnabled());
        assertFalse(cfg.enabled());
        assertFalse(cfg.tbdrShaderOpt());
        assertFalse(cfg.fastNearestSampling());
        assertFalse(cfg.neonQuadOptimizer());
        assertFalse(cfg.greedyQuadMerging());
        assertFalse(cfg.umaZeroCopyStaging());
        assertFalse(cfg.vulkanHiZCulling());
        assertFalse(cfg.pCoreThreadPinning());
        assertFalse(cfg.phase2VulkanOpt());
        assertFalse(cfg.phase2UmaOpt());
        assertFalse(cfg.phase2SchedOpt());
        assertFalse(cfg.phase2SoftwareHiZ());
        assertFalse(cfg.phase2ShaderOpt());
        assertEquals(0, cfg.chunkBuilderThreadsOverride());
        assertTrue(cfg.f3TelemetryOverlay(), "F3 overlay stays visible during A/B comparison");
        assertEquals("Borealium: OFF (Sodium Baseline)", cfg.statusLabel());

        // Toggle back ON -> restores exact MAX_FPS + custom thread override
        assertTrue(cfg.toggleEnabled());
        assertTrue(cfg.enabled());
        assertTrue(cfg.tbdrShaderOpt());
        assertTrue(cfg.greedyQuadMerging());
        assertTrue(cfg.vulkanHiZCulling());
        assertEquals(8, cfg.chunkBuilderThreadsOverride());
        assertEquals("Borealium: ON (Max FPS)", cfg.statusLabel());

        // If explicitly switched to DISABLED preset, toggling ON restores lastActivePreset (MAX_FPS)
        cfg.applyPreset(BorealiumPreset.DISABLED);
        assertFalse(cfg.enabled());
        assertTrue(cfg.toggleEnabled());
        assertEquals(BorealiumPreset.MAX_FPS, cfg.preset());
        assertTrue(cfg.enabled());
        assertTrue(cfg.vulkanHiZCulling());
    }

    @Test
    void initRegistersConfigWithBorealiumServicesAndCreatesFile(@TempDir Path tempDir) {
        Path configFile = tempDir.resolve("borealium.json");
        BorealiumConfig initialized = BorealiumConfig.init(configFile);

        assertSame(initialized, BorealiumServices.config());
        assertTrue(BorealiumServices.isActive());
        assertTrue(Files.exists(configFile));
    }

    @Test
    void phase2TogglesRespectMasterEnableAndPreserveRawValues() {
        BorealiumConfig cfg = new BorealiumConfig();
        assertTrue(cfg.phase2VulkanOpt());
        assertTrue(cfg.phase2UmaOpt());
        assertTrue(cfg.phase2SchedOpt());
        assertTrue(cfg.phase2SoftwareHiZ());
        assertTrue(cfg.phase2ShaderOpt());

        cfg.setPhase2UmaOpt(false);
        cfg.setPhase2SoftwareHiZ(false);
        assertFalse(cfg.phase2UmaOpt());
        assertFalse(cfg.phase2SoftwareHiZ());
        assertTrue(cfg.phase2VulkanOpt());

        cfg.setEnabled(false);
        assertFalse(cfg.phase2VulkanOpt());
        assertFalse(cfg.phase2SchedOpt());
        assertFalse(cfg.phase2ShaderOpt());
        assertTrue(cfg.rawPhase2VulkanOpt());
        assertFalse(cfg.rawPhase2UmaOpt());
        assertTrue(cfg.rawPhase2SchedOpt());
        assertFalse(cfg.rawPhase2SoftwareHiZ());
        assertTrue(cfg.rawPhase2ShaderOpt());

        cfg.setEnabled(true);
        assertTrue(cfg.phase2VulkanOpt());
        assertFalse(cfg.phase2UmaOpt());
        assertTrue(cfg.phase2SchedOpt());
        assertFalse(cfg.phase2SoftwareHiZ());
        assertTrue(cfg.phase2ShaderOpt());
    }

    @Test
    void nativeCommandStreamAndWaylandPresentTogglesSyncToVulkanFastPathConfig() {
        org.aurora.borealium.vk2.VulkanFastPathConfig.resetDefaults();
        try {
            BorealiumConfig cfg = new BorealiumConfig();
            BorealiumServices.setConfig(cfg);
            assertTrue(org.aurora.borealium.vk2.VulkanFastPathConfig.isNativeCommandStreamEnabled());
            assertTrue(org.aurora.borealium.vk2.VulkanFastPathConfig.isUncappedWaylandPresentEnabled());
            assertFalse(org.aurora.borealium.vk2.VulkanFastPathConfig.isAsyncSwapchainPresentEnabled());

            cfg.setNativeCommandStream(false);
            cfg.setAsyncSwapchainPresent(true);
            BorealiumServices.setConfig(cfg);
            assertFalse(org.aurora.borealium.vk2.VulkanFastPathConfig.isNativeCommandStreamEnabled());
            assertTrue(org.aurora.borealium.vk2.VulkanFastPathConfig.isUncappedWaylandPresentEnabled());
            assertTrue(org.aurora.borealium.vk2.VulkanFastPathConfig.isAsyncSwapchainPresentEnabled());

            // Master enable OFF masks all three while preserving raw values
            cfg.setEnabled(false);
            BorealiumServices.setConfig(cfg);
            assertFalse(cfg.nativeCommandStream());
            assertFalse(cfg.uncappedWaylandPresent());
            assertFalse(cfg.asyncSwapchainPresent());
            assertFalse(cfg.rawNativeCommandStream());
            assertTrue(cfg.rawUncappedWaylandPresent());
            assertTrue(cfg.rawAsyncSwapchainPresent());
            assertFalse(org.aurora.borealium.vk2.VulkanFastPathConfig.isUncappedWaylandPresentEnabled());
            assertFalse(org.aurora.borealium.vk2.VulkanFastPathConfig.isAsyncSwapchainPresentEnabled());

            cfg.setEnabled(true);
            cfg.setNativeCommandStream(true);
            cfg.setAsyncSwapchainPresent(true);
            BorealiumServices.setConfig(cfg);
            assertTrue(org.aurora.borealium.vk2.VulkanFastPathConfig.isNativeCommandStreamEnabled());
            assertTrue(org.aurora.borealium.vk2.VulkanFastPathConfig.isUncappedWaylandPresentEnabled());
            assertTrue(org.aurora.borealium.vk2.VulkanFastPathConfig.isAsyncSwapchainPresentEnabled());
        } finally {
            org.aurora.borealium.vk2.VulkanFastPathConfig.resetDefaults();
        }
    }

    @Test
    void disableLossTracksPersistsDisablesAndRefreshesFeatureBits(@TempDir Path tempDir) {
        Path configFile = tempDir.resolve("borealium.json");
        BorealiumConfig cfg = BorealiumConfig.init(configFile);
        assertTrue(cfg.entityParticleOpt());
        assertTrue(cfg.phase2SoftwareHiZ());
        assertTrue(BorealiumServices.hasFeature(BorealiumServices.BIT_ENTITY_PARTICLE_OPT));
        assertTrue(BorealiumServices.hasFeature(BorealiumServices.BIT_P2_HIZ));

        List<BorealiumBenchmark.Track> disabled = BorealiumMod.disableLossTracksAndSave(
                cfg,
                List.of(BorealiumBenchmark.Track.T8, BorealiumBenchmark.Track.P2HIZ)
        );
        assertEquals(List.of(BorealiumBenchmark.Track.T8, BorealiumBenchmark.Track.P2HIZ), disabled);
        assertFalse(cfg.entityParticleOpt());
        assertFalse(cfg.phase2SoftwareHiZ());
        assertFalse(BorealiumServices.hasFeature(BorealiumServices.BIT_ENTITY_PARTICLE_OPT));
        assertFalse(BorealiumServices.hasFeature(BorealiumServices.BIT_P2_HIZ));

        BorealiumConfig reloaded = BorealiumConfig.loadFrom(configFile);
        assertFalse(reloaded.entityParticleOpt());
        assertFalse(reloaded.phase2SoftwareHiZ());
        assertTrue(reloaded.tbdrShaderOpt(), "Unaffected winning tracks must stay enabled");
    }
}
