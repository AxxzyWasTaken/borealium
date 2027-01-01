package org.aurora.borealium;

import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderList;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderListIterable;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.SortedRenderLists;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.minecraft.core.SectionPos;
import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.bench.BorealiumBenchmark;
import org.aurora.borealium.cull.BorealiumCullHooks;
import org.aurora.borealium.gpudriven.GpuDrivenCaps;
import org.aurora.borealium.gpudriven.GpuDrivenTerrainController;
import org.aurora.borealium.hiz2.HiZHysteresisFsm;
import org.aurora.borealium.hiz2.SectionOccluderRegistry;
import org.aurora.borealium.hiz2.SoftwareHiZController;
import org.aurora.borealium.vk.VulkanHiZController;
import org.aurora.borealium.vk2.NativeCommandStreamEncoder;
import org.aurora.borealium.vk2.TexelBufferViewCache;
import org.aurora.borealium.vk2.VulkanFastPathConfig;
import org.joml.Matrix4f;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Cross-subsystem integration verification across the Wave 4 optimization tracks:
 * <ul>
 *   <li>Feature bitmask non-collision across shader, leaf/render-distance, and Vulkan tracks.</li>
 *   <li>Benchmark isolation/ablation config view propagation for Vulkan fast-path flags.</li>
 *   <li>GPU-driven controller lasting-failure fallback allowing Software/Legacy Hi-Z to resume.</li>
 *   <li>Native FFM command stream ordering with GPU-driven {@code OP_DRAW_INDEXED_INDIRECT_COUNT}
 *       followed by explicit flush before dynamic-rendering suspend/barrier/composite.</li>
 * </ul>
 */
final class Wave4CrossSubsystemIntegrationTest {

    @AfterEach
    void tearDown() {
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
        GpuDrivenCaps.resetForTesting();
        GpuDrivenTerrainController.resetForTesting();
        SoftwareHiZController.resetForTesting();
        SectionOccluderRegistry.INSTANCE.clear();
        BorealiumCullHooks.endFinalizeRenderLists();
        VulkanFastPathConfig.resetDefaults();
        TexelBufferViewCache.setSgvulkaniteLoadedForTest(false);
    }

    @Test
    void wave4FeatureBitsAreDistinctAndPropagateCleanly() {
        int[] bits = {
                BorealiumServices.BIT_P2_SHADER,
                BorealiumServices.BIT_TERRAIN_SPIRV_OPT,
                BorealiumServices.BIT_INNER_LEAF_SOLID,
                BorealiumServices.BIT_CIRCULAR_RD_CULL
        };
        int union = 0;
        for (int bit : bits) {
            assertEquals(1, Integer.bitCount(bit), "Each feature bit must be a single power of two");
            assertEquals(0, union & bit, "Feature bits must never collide");
            union |= bit;
        }

        BorealiumConfigView allWave4On = new BorealiumConfigView() {
            @Override public boolean enabled() { return true; }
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
            @Override public boolean f3TelemetryOverlay() { return false; }
            @Override public boolean terrainSpirvOpt() { return true; }
            @Override public boolean innerLeafSolidDemotion() { return true; }
            @Override public boolean circularRenderDistance() { return true; }
            @Override public boolean nativeCommandStream() { return true; }
            @Override public boolean uncappedWaylandPresent() { return true; }
            @Override public boolean asyncSwapchainPresent() { return true; }
        };

        int computed = BorealiumServices.computeFeatureBits(allWave4On);
        assertNotEquals(0, computed & BorealiumServices.BIT_TERRAIN_SPIRV_OPT);
        assertNotEquals(0, computed & BorealiumServices.BIT_INNER_LEAF_SOLID);
        assertNotEquals(0, computed & BorealiumServices.BIT_CIRCULAR_RD_CULL);

        // Verify BorealiumBenchmark isolation views propagate Vulkan fast-path flags cleanly.
        BorealiumServices.setConfig(allWave4On);
        assertTrue(VulkanFastPathConfig.nativeCommandStream);
        assertTrue(VulkanFastPathConfig.uncappedWaylandPresent);
        assertTrue(VulkanFastPathConfig.asyncSwapchainPresent);

        assertTrue(BorealiumBenchmark.INSTANCE.isolateTrack("t3", null));
        assertFalse(VulkanFastPathConfig.nativeCommandStream, "Isolating T3 must turn off P2VK command stream");
        assertFalse(VulkanFastPathConfig.uncappedWaylandPresent, "Isolating T3 must turn off P2VK uncapped present");
        assertFalse(VulkanFastPathConfig.asyncSwapchainPresent, "Isolating T3 must turn off P2VK async present");

        assertTrue(BorealiumBenchmark.INSTANCE.isolateTrack("p2vk", null));
        assertTrue(VulkanFastPathConfig.nativeCommandStream, "Isolating P2VK must preserve nativeCommandStream");
        assertTrue(VulkanFastPathConfig.uncappedWaylandPresent, "Isolating P2VK must preserve uncappedWaylandPresent");
        assertTrue(VulkanFastPathConfig.asyncSwapchainPresent, "Isolating P2VK must preserve asyncSwapchainPresent");

        assertTrue(BorealiumBenchmark.INSTANCE.isolateTrack("off", null));
        assertFalse(VulkanFastPathConfig.nativeCommandStream, "Baseline off must disable nativeCommandStream");
        assertFalse(VulkanFastPathConfig.uncappedWaylandPresent, "Baseline off must disable uncappedWaylandPresent");
        assertFalse(VulkanFastPathConfig.asyncSwapchainPresent, "Baseline off must disable asyncSwapchainPresent");

        assertTrue(BorealiumBenchmark.INSTANCE.isolateTrack("reset", null));
        assertTrue(VulkanFastPathConfig.nativeCommandStream);
        assertTrue(VulkanFastPathConfig.uncappedWaylandPresent);
        assertTrue(VulkanFastPathConfig.asyncSwapchainPresent);
    }

    @Test
    void gpuDrivenFallbackRestoresRealSoftwareHiZCullingEndToEnd() {
        GpuDrivenCaps.resetForTesting();
        GpuDrivenTerrainController.resetForTesting();
        SoftwareHiZController.resetForTesting();
        SectionOccluderRegistry.INSTANCE.clear();
        GpuDrivenCaps.setStartupOptInForTesting(true);
        GpuDrivenCaps.setPolydiumOverrideForTesting(false);
        GpuDrivenCaps.setIrisActiveOverrideForTesting(false);
        GpuDrivenCaps.setDrawIndirectCountForTesting(true);

        // Real-world GPU-driven + Software Hi-Z configuration: BIT_ENABLED | BIT_VULKAN_HIZ | BIT_P2_HIZ.
        // Track 6 (.t6.) Legacy Vulkan Hi-Z is inactive, so fallback MUST restore E-core Software Hi-Z
        // even though BIT_VULKAN_HIZ remains set!
        int bits = BorealiumServices.BIT_ENABLED | BorealiumServices.BIT_VULKAN_HIZ | BorealiumServices.BIT_P2_HIZ;
        BorealiumServices.featureBits = bits;
        assertTrue(SoftwareHiZController.isEnabled(),
                "SoftwareHiZController must be enabled when BIT_P2_HIZ is set and native library is loaded");

        // 1. Healthy GPU-driven terrain owns occlusion culling and suppresses Software Hi-Z.
        assertTrue(GpuDrivenCaps.isGpuDrivenActive());
        assertTrue(GpuDrivenTerrainController.isControllerReadyForFrame());
        assertEquals(BorealiumCullHooks.ActiveHiZMode.GPU_DRIVEN, BorealiumCullHooks.selectActiveHiZMode(bits));
        assertFalse(SoftwareHiZController.isActiveForPrepare(),
                "Healthy GPU-driven terrain must suppress Software Hi-Z prepare consumption");
        BorealiumCullHooks.beginFinalizeRenderLists(16);
        assertFalse(BorealiumCullHooks.shouldDeferBatchInvalidation(),
                "Healthy GPU-driven terrain suppresses Software Hi-Z deferral");

        // 2. Lasting failure 1: nativeInitFailed -> restores SOFTWARE_ECORE even with BIT_VULKAN_HIZ set.
        //    Legacy VulkanHiZController must short-circuit cleanly to false without .t6. mixins applied.
        assertFalse(BorealiumServices.areLegacyVulkanHiZMixinsApplied());
        assertFalse(VulkanHiZController.isActive());
        GpuDrivenTerrainController.setNativeInitFailedForTesting(true);
        assertFalse(GpuDrivenTerrainController.isControllerReadyForFrame());
        assertEquals(BorealiumCullHooks.ActiveHiZMode.SOFTWARE_ECORE, BorealiumCullHooks.selectActiveHiZMode(bits));
        assertTrue(SoftwareHiZController.isActiveForPrepare(),
                "nativeInitFailed must re-enable Software Hi-Z prepare consumption despite BIT_VULKAN_HIZ");
        BorealiumCullHooks.beginFinalizeRenderLists(16);
        assertFalse(BorealiumCullHooks.shouldDeferBatchInvalidation(),
                "SOFTWARE_ECORE alone must NOT defer Sodium's ChunkRenderList.prepareForRender invalidation");

        // 3. Lasting failure 2: incompatibleRenderPassDetected -> restores SOFTWARE_ECORE.
        GpuDrivenTerrainController.setNativeInitFailedForTesting(false);
        GpuDrivenTerrainController.setIncompatibleRenderPassForTesting(true);
        assertFalse(GpuDrivenTerrainController.isControllerReadyForFrame());
        assertEquals(BorealiumCullHooks.ActiveHiZMode.SOFTWARE_ECORE, BorealiumCullHooks.selectActiveHiZMode(bits));
        assertTrue(SoftwareHiZController.isActiveForPrepare());

        // 4. Repeating per-frame fallback (2 consecutive frames) -> restores SOFTWARE_ECORE.
        GpuDrivenTerrainController.setIncompatibleRenderPassForTesting(false);
        GpuDrivenTerrainController.recordFrameFallbackForTesting();
        assertTrue(GpuDrivenTerrainController.isControllerReadyForFrame(),
                "Single transient fallback should not immediately churn Software Hi-Z");
        GpuDrivenTerrainController.recordFrameFallbackForTesting();
        assertFalse(GpuDrivenTerrainController.isControllerReadyForFrame(),
                "Consecutive repeating fallbacks must yield Hi-Z ownership back to Software Hi-Z");
        assertEquals(BorealiumCullHooks.ActiveHiZMode.SOFTWARE_ECORE, BorealiumCullHooks.selectActiveHiZMode(bits));
        assertTrue(SoftwareHiZController.isActiveForPrepare());

        // 5. End-to-end proof: with BIT_VULKAN_HIZ STILL SET after nativeInitFailed, run a real
        //    E-core Software Hi-Z job + SoftwareHiZController.onPrepareChunkRender() and verify
        //    an occluded section behind a solid occluder wall is ACTUALLY culled!
        GpuDrivenTerrainController.resetForTesting();
        GpuDrivenTerrainController.setNativeInitFailedForTesting(true);
        assertEquals(BorealiumCullHooks.ActiveHiZMode.SOFTWARE_ECORE, BorealiumCullHooks.selectActiveHiZMode(bits));

        // Register a solid mountain wall across sx in [-3..2], sy in [-1..2], sz = -2
        long[] solidMask = new long[64];
        Arrays.fill(solidMask, -1L);
        for (int ox = -3; ox <= 2; ox++) {
            for (int oy = -1; oy <= 2; oy++) {
                SectionOccluderRegistry.INSTANCE.extractAndPut(ox, oy, -2, solidMask, 4096);
            }
        }

        double camX = 0.0, camY = 8.0, camZ = 0.0;
        Matrix4f proj = new Matrix4f().setPerspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 512.0f, 0.05f, true);
        Matrix4f view = new Matrix4f().lookAt(0.0f, 0.0f, 0.0f, 0.0f, 0.0f, -1.0f, 0.0f, 1.0f, 0.0f);
        Matrix4f vp = new Matrix4f(proj).mul(view);

        // 1250 sections (>= 1200 V_FORCE threshold): wall occluders, 200 hidden behind wall, rest visible above
        int totalSections = 1250;
        int[] coords = new int[totalSections * 3];
        float[] aabbs = new float[totalSections * 6];
        int idx = 0;
        for (int ox = -3; ox <= 2; ox++) {
            for (int oy = -1; oy <= 2; oy++) {
                putSectionAabb(coords, aabbs, idx++, ox, oy, -2, camX, camY, camZ);
            }
        }
        putSectionAabb(coords, aabbs, idx++, 0, 0, -4, camX, camY, camZ);
        for (int i = 1; i < 200; i++) {
            int ux = -2 + (i % 4);
            int uy = -1 + ((i / 4) % 3);
            int uz = -5 - (i / 12);
            putSectionAabb(coords, aabbs, idx++, ux, uy, uz, camX, camY, camZ);
        }
        int extra = 0;
        while (idx < totalSections) {
            int sx = -10 + (extra % 20);
            int sy = 6 + ((extra / 20) % 4);
            int sz = -4 - (extra / 80);
            putSectionAabb(coords, aabbs, idx++, sx, sy, sz, camX, camY, camZ);
            extra++;
        }

        // Run PROBE frames + consume via onPrepareChunkRender (exercises real isActiveForPrepare() gate)
        for (int f = 0; f < HiZHysteresisFsm.PROBE_FRAMES; f++) {
            float yaw = f * 0.1f;
            assertTrue(SoftwareHiZController.submitSyncForTest(
                    vp, camX, camY, camZ, yaw, 0.0f, 2.0f, totalSections, coords, aabbs),
                    "Software Hi-Z job must execute on PROBE frame " + f);
            SoftwareHiZController.onPrepareChunkRender(null, null);
        }
        assertEquals(HiZHysteresisFsm.State.ACTIVE, SoftwareHiZController.getFsmState(),
                "High-yield scene must enter ACTIVE state via onPrepareChunkRender with BIT_VULKAN_HIZ still set");
        assertTrue(SoftwareHiZController.isCullingMaskActive(),
                "Software Hi-Z culling mask must become active through onPrepareChunkRender with BIT_VULKAN_HIZ set");
        assertTrue(SoftwareHiZController.getLastCulledCount() >= 150,
                "Real Software Hi-Z must cull occluded sections behind the solid wall");
        assertFalse(SoftwareHiZController.isSectionVisible(0, 0, -4),
                "Occluded section (0, 0, -4) behind solid wall at z=-2 must actually be culled");
        assertTrue(SoftwareHiZController.isSectionVisible(0, 0, -2),
                "Front wall occluder section (0, 0, -2) must remain visible");
    }

    @Test
    void softwareHiZOnlyModePreservesSodiumSectionSetInvalidation() {
        GpuDrivenCaps.resetForTesting();
        GpuDrivenTerrainController.resetForTesting();
        SoftwareHiZController.resetForTesting();
        GpuDrivenCaps.setStartupOptInForTesting(true);
        GpuDrivenCaps.setPolydiumOverrideForTesting(false);
        GpuDrivenCaps.setIrisActiveOverrideForTesting(false);
        GpuDrivenCaps.setDrawIndirectCountForTesting(true);
        GpuDrivenTerrainController.setNativeInitFailedForTesting(true);

        // SOFTWARE_ECORE active with tight-AABB, front-to-back, and circular RD all disabled
        // (e.g. MAX_FPS / fallback configuration): beginFinalizeRenderLists MUST NOT defer
        // Sodium's ChunkRenderList.prepareForRender batch invalidation.
        int softwareOnlyBits = BorealiumServices.BIT_ENABLED
                | BorealiumServices.BIT_VULKAN_HIZ
                | BorealiumServices.BIT_P2_HIZ;
        BorealiumServices.featureBits = softwareOnlyBits;
        assertEquals(BorealiumCullHooks.ActiveHiZMode.SOFTWARE_ECORE,
                BorealiumCullHooks.selectActiveHiZMode(softwareOnlyBits));

        BorealiumCullHooks.beginFinalizeRenderLists(16);
        assertFalse(BorealiumCullHooks.shouldDeferBatchInvalidation(),
                "SOFTWARE_ECORE-only mode must leave ChunkRenderList.prepareForRender active");

        TrackingRenderRegion region = new TrackingRenderRegion(0, 0, 0);
        ChunkRenderList list = region.getRenderList();
        SectionPos sameCameraSection = SectionPos.of(0, 0, 0);

        list.reset(1);
        list.add(0);
        list.prepareForRender(sameCameraSection, null);
        assertEquals(1, region.clearAllCalls, "Initial section set must trigger batch invalidation");

        // Adding a new section inside the same camera section must invalidate cached batches.
        list.reset(2);
        list.add(0);
        list.add(1);
        list.prepareForRender(sameCameraSection, null);
        assertEquals(2, region.clearAllCalls,
                "Adding a section to a cached region in SOFTWARE_ECORE-only mode must invalidate batches");
        BorealiumCullHooks.endFinalizeRenderLists();

        // Sanity check: when Track 5 tight-AABB culling IS active, deferral remains enabled because
        // processRenderLists will run applyResultsToRenderLists and own post-cull invalidation.
        BorealiumServices.featureBits = softwareOnlyBits | BorealiumServices.BIT_TIGHT_AABB_CULL;
        BorealiumCullHooks.beginFinalizeRenderLists(16);
        assertTrue(BorealiumCullHooks.shouldDeferBatchInvalidation());
        BorealiumCullHooks.endFinalizeRenderLists();
    }

    @Test
    void softwareToGpuHandoffHealsTranslucentAndBlocksStaleMaskOnTransientFallback() {
        GpuDrivenCaps.resetForTesting();
        GpuDrivenTerrainController.resetForTesting();
        SoftwareHiZController.resetForTesting();
        SectionOccluderRegistry.INSTANCE.clear();
        GpuDrivenCaps.setStartupOptInForTesting(true);
        GpuDrivenCaps.setPolydiumOverrideForTesting(false);
        GpuDrivenCaps.setIrisActiveOverrideForTesting(false);
        GpuDrivenCaps.setDrawIndirectCountForTesting(true);

        int bits = BorealiumServices.BIT_ENABLED
                | BorealiumServices.BIT_VULKAN_HIZ
                | BorealiumServices.BIT_P2_HIZ;
        BorealiumServices.featureBits = bits;

        // Non-failure empty renderLists exit must NOT count toward consecutiveFrameFallbacks.
        assertFalse(GpuDrivenTerrainController.beginFramePrepare(SortedRenderLists.empty(), null, null, null));
        assertFalse(GpuDrivenTerrainController.beginFramePrepare(SortedRenderLists.empty(), null, null, null));
        assertTrue(GpuDrivenTerrainController.isControllerReadyForFrame(),
                "Empty renderLists must not trip consecutiveFrameFallbacks threshold");

        // Enter SOFTWARE_ECORE via 2 consecutive genuine GPU-driven frame fallbacks.
        GpuDrivenTerrainController.recordFrameFallbackForTesting();
        GpuDrivenTerrainController.recordFrameFallbackForTesting();
        assertEquals(BorealiumCullHooks.ActiveHiZMode.SOFTWARE_ECORE,
                BorealiumCullHooks.selectActiveHiZMode(bits));

        // Real Sodium RenderRegion whose local index 0 sits directly behind the solid wall at z = -2.
        TrackingRenderRegion occludedRegion = new TrackingRenderRegion(0, 0, -1);
        ChunkRenderList occludedList = occludedRegion.getRenderList();
        occludedList.reset(1);
        occludedList.add(0);
        ChunkRenderListIterable realLists = singleRegionIterable(occludedList);
        int targetSx = occludedRegion.getChunkX();
        int targetSy = occludedRegion.getChunkY();
        int targetSz = occludedRegion.getChunkZ();

        long[] solidMask = new long[64];
        Arrays.fill(solidMask, -1L);
        for (int ox = -3; ox <= 2; ox++) {
            for (int oy = -1; oy <= 2; oy++) {
                SectionOccluderRegistry.INSTANCE.extractAndPut(ox, oy, -2, solidMask, 4096);
            }
        }

        double camX = 0.0, camY = 8.0, camZ = 0.0;
        Matrix4f proj = new Matrix4f().setPerspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 512.0f, 0.05f, true);
        Matrix4f view = new Matrix4f().lookAt(0.0f, 0.0f, 0.0f, 0.0f, 0.0f, -1.0f, 0.0f, 1.0f, 0.0f);
        Matrix4f vp = new Matrix4f(proj).mul(view);

        int totalSections = 1250;
        int[] coords = new int[totalSections * 3];
        float[] aabbs = new float[totalSections * 6];
        int idx = 0;
        for (int ox = -3; ox <= 2; ox++) {
            for (int oy = -1; oy <= 2; oy++) {
                putSectionAabb(coords, aabbs, idx++, ox, oy, -2, camX, camY, camZ);
            }
        }
        putSectionAabb(coords, aabbs, idx++, targetSx, targetSy, targetSz, camX, camY, camZ);
        for (int i = 1; i < 200; i++) {
            int ux = -2 + (i % 4);
            int uy = -1 + ((i / 4) % 3);
            int uz = -5 - (i / 12);
            if (ux == targetSx && uy == targetSy && uz == targetSz) {
                uz -= 2;
            }
            putSectionAabb(coords, aabbs, idx++, ux, uy, uz, camX, camY, camZ);
        }
        int extra = 0;
        while (idx < totalSections) {
            int sx = -10 + (extra % 20);
            int sy = 6 + ((extra / 20) % 4);
            int sz = -4 - (extra / 80);
            putSectionAabb(coords, aabbs, idx++, sx, sy, sz, camX, camY, camZ);
            extra++;
        }

        // 1. Activate Software Hi-Z and confirm occludedRegion is tracked and culled.
        for (int f = 0; f < HiZHysteresisFsm.PROBE_FRAMES; f++) {
            assertTrue(SoftwareHiZController.submitSyncForTest(
                    vp, camX, camY, camZ, f * 0.1f, 0.0f, 2.0f, totalSections, coords, aabbs));
            SoftwareHiZController.onPrepareChunkRender(realLists, null);
        }
        assertTrue(SoftwareHiZController.isCullingMaskActive());
        assertFalse(SoftwareHiZController.isSectionVisible(targetSx, targetSy, targetSz),
                "Target region section must be culled while Software Hi-Z is active");
        assertEquals(1, SoftwareHiZController.getRegionDiffTracker().trackedRegionCount(),
                "Region diff tracker must record the culled region");
        assertTrue(occludedRegion.clearedPasses.contains(DefaultTerrainRenderPasses.TRANSLUCENT));

        // 2. Switch ownership to GPU-driven active (frameActive=true, consecutiveFrameFallbacks=0):
        //    DefaultChunkRendererP2HiZMixin still invokes onPrepareChunkRender, which MUST clear
        //    the stale software mask/FSM and heal TRANSLUCENT/SOLID/CUTOUT cached batches!
        occludedRegion.clearedPasses.clear();
        GpuDrivenTerrainController.setFrameActiveForTesting(true);
        assertFalse(SoftwareHiZController.isActiveForPrepare());
        int healed = SoftwareHiZController.onPrepareChunkRender(realLists, null);
        assertEquals(1, healed, "GPU-driven handoff must heal the previously culled region");
        assertEquals(0, SoftwareHiZController.getRegionDiffTracker().trackedRegionCount(),
                "Tracked region count must drop to 0 after handoff healing");
        assertTrue(occludedRegion.clearedPasses.contains(DefaultTerrainRenderPasses.SOLID),
                "GPU-driven handoff must heal SOLID batch");
        assertTrue(occludedRegion.clearedPasses.contains(DefaultTerrainRenderPasses.CUTOUT),
                "GPU-driven handoff must heal CUTOUT batch");
        assertTrue(occludedRegion.clearedPasses.contains(DefaultTerrainRenderPasses.TRANSLUCENT),
                "GPU-driven handoff must heal TRANSLUCENT batch");
        assertFalse(SoftwareHiZController.isCullingMaskActive(),
                "Software Hi-Z mask must be immediately deactivated on GPU-driven handoff");
        assertEquals(HiZHysteresisFsm.State.SLEEP, SoftwareHiZController.getFsmState(),
                "Software Hi-Z FSM must reset to SLEEP on ownership handoff");

        // 3. Single transient GPU fallback frame (frameActive=false, consecutiveFrameFallbacks=1 < 2):
        //    Software Hi-Z must NOT cull anything using its old mask!
        GpuDrivenTerrainController.setFrameActiveForTesting(false);
        GpuDrivenTerrainController.recordFrameFallbackForTesting();
        assertTrue(GpuDrivenTerrainController.isControllerReadyForFrame());
        assertEquals(BorealiumCullHooks.ActiveHiZMode.GPU_DRIVEN,
                BorealiumCullHooks.selectActiveHiZMode(bits));
        assertEquals(0, SoftwareHiZController.onPrepareChunkRender(realLists, null));
        assertFalse(SoftwareHiZController.isCullingMaskActive(),
                "Single transient GPU fallback must NEVER cull with a stale software mask");
        assertTrue(SoftwareHiZController.isSectionVisible(targetSx, targetSy, targetSz),
                "Target section must be conservatively visible during single transient GPU fallback");
        assertFalse(SoftwareHiZController.consumeReadyMask(),
                "Pre-handoff completed mask must not reactivate before a fresh post-resume submission");

        // 4. Second consecutive fallback returns ownership to SOFTWARE_ECORE, but without a fresh
        //    submission the pre-handoff mask must STILL stay blocked until fresh PROBE frames run.
        GpuDrivenTerrainController.recordFrameFallbackForTesting();
        assertEquals(BorealiumCullHooks.ActiveHiZMode.SOFTWARE_ECORE,
                BorealiumCullHooks.selectActiveHiZMode(bits));
        assertEquals(0, SoftwareHiZController.onPrepareChunkRender(realLists, null));
        assertFalse(SoftwareHiZController.isCullingMaskActive(),
                "Stale pre-handoff mask must stay blocked even after ownership returns to SOFTWARE_ECORE");
        assertTrue(SoftwareHiZController.isSectionVisible(targetSx, targetSy, targetSz));

        // 5. Fresh post-resume submissions cleanly re-enable Software Hi-Z culling.
        for (int f = 0; f < HiZHysteresisFsm.PROBE_FRAMES; f++) {
            assertTrue(SoftwareHiZController.submitSyncForTest(
                    vp, camX, camY, camZ, f * 0.1f, 0.0f, 2.0f, totalSections, coords, aabbs));
            SoftwareHiZController.onPrepareChunkRender(realLists, null);
        }
        assertTrue(SoftwareHiZController.isCullingMaskActive(),
                "Fresh post-resume submissions must cleanly re-activate Software Hi-Z");
        assertFalse(SoftwareHiZController.isSectionVisible(targetSx, targetSy, targetSz));
    }

    private static ChunkRenderListIterable singleRegionIterable(ChunkRenderList list) {
        return new ChunkRenderListIterable() {
            @Override
            public Iterator<ChunkRenderList> iterator(boolean reverse) {
                return Collections.singletonList(list).iterator();
            }
        };
    }

    private static final class TrackingRenderRegion extends RenderRegion {
        int clearAllCalls = 0;
        final List<TerrainRenderPass> clearedPasses = new ArrayList<>();

        TrackingRenderRegion(int x, int y, int z) {
            super(x, y, z, null);
        }

        @Override
        public int getSectionFlags(int index) {
            return 1;
        }

        @Override
        public void clearAllCachedBatches() {
            clearAllCalls++;
        }

        @Override
        public void clearCachedBatchFor(TerrainRenderPass pass) {
            clearedPasses.add(pass);
        }
    }

    private static void putSectionAabb(
            int[] coords, float[] aabbs, int idx,
            int sx, int sy, int sz,
            double camX, double camY, double camZ
    ) {
        coords[idx * 3] = sx;
        coords[idx * 3 + 1] = sy;
        coords[idx * 3 + 2] = sz;
        float x0 = (float) ((sx << 4) - camX);
        float y0 = (float) ((sy << 4) - camY);
        float z0 = (float) ((sz << 4) - camZ);
        aabbs[idx * 6] = x0;
        aabbs[idx * 6 + 1] = y0;
        aabbs[idx * 6 + 2] = z0;
        aabbs[idx * 6 + 3] = x0 + 16.0f;
        aabbs[idx * 6 + 4] = y0 + 16.0f;
        aabbs[idx * 6 + 5] = z0 + 16.0f;
    }

    @Test
    void commandStreamOrdersGpuDrivenIndirectCountStrictlyBeforeSuspendBarrier() throws Throwable {
        VulkanFastPathConfig.enabled = true;
        VulkanFastPathConfig.nativeCommandStream = true;
        TexelBufferViewCache.setSgvulkaniteLoadedForTest(false);

        List<String> timeline = new ArrayList<>();
        Linker linker = Linker.nativeLinker();
        MethodHandles.Lookup lookup = MethodHandles.lookup();

        try (Arena arena = Arena.ofConfined()) {
            long pfnBindVb = upcall(arena, linker, lookup, timeline, "vkCmdBindVertexBuffers",
                    MethodType.methodType(void.class, MemorySegment.class, int.class, int.class, MemorySegment.class, MemorySegment.class),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            long pfnPushConst = upcall(arena, linker, lookup, timeline, "vkCmdPushConstants",
                    MethodType.methodType(void.class, MemorySegment.class, long.class, int.class, int.class, int.class, MemorySegment.class),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
            long pfnDrawIndirectCount = upcall(arena, linker, lookup, timeline, "vkCmdDrawIndexedIndirectCount",
                    MethodType.methodType(void.class, MemorySegment.class, long.class, long.class, long.class, long.class, int.class, int.class),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));

            try (NativeCommandStreamEncoder encoder = NativeCommandStreamEncoder.createForTest(
                    NativeCommandStreamEncoder.DEFAULT_STREAM_CAPACITY_BYTES,
                    false, // upcallStub requires non-critical downcall
                    true,
                    null,
                    0L, 0L, pfnPushConst, pfnBindVb, 0L, 0L, 0L, 0L, 0L, 0L, 0L, pfnDrawIndirectCount)) {
                assertNotNull(encoder, "NativeCommandStreamEncoder must initialize with native FFM bridge");
                long fakeCb = 0x1000L;

                // Region 1 + Region 2 streamed (GPU-driven terrain loop + native command stream)
                ByteBuffer pc = ByteBuffer.allocateDirect(16).order(ByteOrder.nativeOrder());
                pc.putInt(0, 42);
                assertTrue(encoder.encodeBindVertexBuffersRaw(null, fakeCb, 0, new long[]{0xA001L}, new long[]{0L}, 1));
                assertTrue(encoder.encodePushConstantsRaw(null, fakeCb, 0xB001L, VK10.VK_SHADER_STAGE_VERTEX_BIT, 0, pc));
                assertTrue(encoder.encodeDrawIndexedIndirectCountRaw(null, fakeCb, 0xC001L, 0L, 0xD001L, 0L, 64, 20));
                assertTrue(encoder.encodeBindVertexBuffersRaw(null, fakeCb, 0, new long[]{0xA002L}, new long[]{64L}, 1));
                assertTrue(encoder.encodeDrawIndexedIndirectCountRaw(null, fakeCb, 0xC001L, 1280L, 0xD001L, 4L, 32, 20));
                assertEquals(5, encoder.pendingCommandCount());
                assertTrue(timeline.isEmpty(), "Commands must remain batched until flush boundary");

                // Simulate gpudriven$suspendDynamicRendering() flushing before vkCmdEndRendering
                encoder.flush();
                timeline.add("vkCmdEndRendering");
                timeline.add("nativeRecordMidFrameHiZAndPhase2");
                timeline.add("vkCmdBeginRendering(Phase2)");

                assertEquals(List.of(
                        "vkCmdBindVertexBuffers",
                        "vkCmdPushConstants",
                        "vkCmdDrawIndexedIndirectCount",
                        "vkCmdBindVertexBuffers",
                        "vkCmdDrawIndexedIndirectCount",
                        "vkCmdEndRendering",
                        "nativeRecordMidFrameHiZAndPhase2",
                        "vkCmdBeginRendering(Phase2)"
                ), timeline);
                assertEquals(0, encoder.pendingCommandCount());
            }
        }
    }

    private static long upcall(
            Arena arena,
            Linker linker,
            MethodHandles.Lookup lookup,
            List<String> timeline,
            String name,
            MethodType type,
            FunctionDescriptor desc
    ) throws Throwable {
        MethodHandle target = MethodHandles.insertArguments(
                lookup.findStatic(Wave4CrossSubsystemIntegrationTest.class, "recordCall",
                        MethodType.methodType(void.class, List.class, String.class)),
                0, timeline, name);
        MethodHandle adapted = MethodHandles.dropArguments(target, 0, type.parameterArray());
        return linker.upcallStub(adapted, desc, arena).address();
    }

    @SuppressWarnings("unused")
    private static void recordCall(List<String> timeline, String name) {
        timeline.add(name);
    }
}
