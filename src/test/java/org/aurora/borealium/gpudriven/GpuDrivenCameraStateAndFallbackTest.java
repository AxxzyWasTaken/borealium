package org.aurora.borealium.gpudriven;

import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import org.aurora.borealium.api.BorealiumNative;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.cull.BorealiumCullHooks;
import org.aurora.borealium.hiz2.SoftwareHiZController;
import org.joml.Matrix4f;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class GpuDrivenCameraStateAndFallbackTest {

    @AfterEach
    void cleanup() {
        GpuDrivenCaps.resetForTesting();
        GpuDrivenTerrainController.resetForTesting();
    }

    @Test
    void drawIndirectCountFeatureSetConstructsCleanlyAndGatesSeamlessFallback() {
        // Verifies exact RenderPearl VK12_FEATURES_STRUCT -> VkPhysicalDeviceVulkan12Features.drawIndirectCount
        FeatureSet fs = GpuDrivenCaps.drawIndirectCountFeatureSet();
        assertNotNull(fs);
        assertEquals("Borealium Draw Indirect Count", fs.name());

        // Hardware support requires ALL five prerequisites
        assertTrue(GpuDrivenCaps.evaluateHardwareSupport(true, true, true, true, true));
        assertFalse(GpuDrivenCaps.evaluateHardwareSupport(false, true, true, true, true));
        assertFalse(GpuDrivenCaps.evaluateHardwareSupport(true, false, true, true, true));
        assertFalse(GpuDrivenCaps.evaluateHardwareSupport(true, true, false, true, true));
        assertFalse(GpuDrivenCaps.evaluateHardwareSupport(true, true, true, false, true));
        assertFalse(GpuDrivenCaps.evaluateHardwareSupport(true, true, true, true, false));

        // Missing drawIndirectCount -> seamless fallback (inactive)
        GpuDrivenCaps.setEnabledForTesting(true);
        GpuDrivenCaps.setPolydiumOverrideForTesting(false);
        GpuDrivenCaps.setIrisActiveOverrideForTesting(false);
        GpuDrivenCaps.setDrawIndirectCountForTesting(false);
        assertFalse(GpuDrivenCaps.isGpuDrivenActive());
        assertFalse(GpuDrivenCaps.shouldTrackSectionMetadata());

        // Supported drawIndirectCount -> active
        GpuDrivenCaps.setDrawIndirectCountForTesting(true);
        assertTrue(GpuDrivenCaps.isGpuDrivenActive());
        assertTrue(GpuDrivenCaps.shouldTrackSectionMetadata());

        // Polydium loaded -> falls back cleanly
        GpuDrivenCaps.setPolydiumOverrideForTesting(true);
        assertFalse(GpuDrivenCaps.isGpuDrivenActive());
        assertFalse(GpuDrivenCaps.shouldTrackSectionMetadata());
        assertFalse(GpuDrivenCaps.shouldRequestDrawIndirectCountFeatureSet());
        GpuDrivenCaps.setPolydiumOverrideForTesting(false);

        // Iris shader pack active -> falls back cleanly, keeps metadata tracking alive for instant resume
        GpuDrivenCaps.setIrisActiveOverrideForTesting(true);
        assertFalse(GpuDrivenCaps.isGpuDrivenActive());
        assertTrue(GpuDrivenCaps.shouldTrackSectionMetadata());
        GpuDrivenCaps.setIrisActiveOverrideForTesting(false);

        // Config disabled -> falls back cleanly and disables metadata tracking overhead
        GpuDrivenCaps.setEnabledForTesting(false);
        assertFalse(GpuDrivenCaps.isGpuDrivenActive());
        assertFalse(GpuDrivenCaps.shouldTrackSectionMetadata());
        assertFalse(GpuDrivenCaps.shouldRequestDrawIndirectCountFeatureSet());
    }

    @Test
    void gpuDrivenTerrainDefaultsToOptInUntilHardwareBenchmarked() {
        int savedBits = BorealiumServices.featureBits;
        try {
            BorealiumServices.featureBits = BorealiumServices.BIT_ENABLED | BorealiumServices.BIT_VULKAN_HIZ;
            GpuDrivenCaps.setPolydiumOverrideForTesting(false);
            GpuDrivenCaps.setIrisActiveOverrideForTesting(false);
            GpuDrivenCaps.setDrawIndirectCountForTesting(true);
            // Without -Dborealium.gpuDrivenTerrain=true or test override, feature stays opt-in (false).
            assertFalse(GpuDrivenCaps.isConfigEnabled());
            assertFalse(GpuDrivenCaps.isGpuDrivenActive());
            assertFalse(GpuDrivenCaps.shouldTrackSectionMetadata());
            assertFalse(GpuDrivenCaps.shouldRequestDrawIndirectCountFeatureSet());
        } finally {
            BorealiumServices.featureBits = savedBits;
        }
    }

    @Test
    void missingRequiredRuntimeMixinDisablesGpuDrivenTerrainCleanly() {
        GpuDrivenCaps.setEnabledForTesting(true);
        GpuDrivenCaps.setPolydiumOverrideForTesting(false);
        GpuDrivenCaps.setIrisActiveOverrideForTesting(false);
        GpuDrivenCaps.setDrawIndirectCountForTesting(true);

        GpuDrivenCaps.enableMixinVerification();
        assertFalse(GpuDrivenCaps.areRequiredMixinsApplied());
        assertEquals(11, GpuDrivenCaps.missingRequiredMixins().size());
        assertFalse(GpuDrivenCaps.isGpuDrivenActive(), "Must disable when required mixins have not applied");

        String[] required = {
                "org.aurora.borealium.mixin.gpudriven.VulkanCommandEncoderGpuDrivenMixin",
                "org.aurora.borealium.mixin.gpudriven.VulkanRenderPassGpuDrivenMixin",
                "org.aurora.borealium.mixin.gpudriven.FrontendRenderPassGpuDrivenMixin",
                "org.aurora.borealium.mixin.gpudriven.VulkanGpuTextureGpuDrivenMixin",
                "org.aurora.borealium.mixin.gpudriven.DefaultChunkRendererGpuDrivenMixin",
                "org.aurora.borealium.mixin.gpudriven.SodiumWorldRendererGpuDrivenMixin",
                "org.aurora.borealium.mixin.gpudriven.RenderRegionGpuDrivenMixin",
                "org.aurora.borealium.mixin.gpudriven.RenderRegionManagerGpuDrivenMixin",
                "org.aurora.borealium.mixin.gpudriven.SectionRenderDataStorageGpuDrivenMixin",
                "org.aurora.borealium.mixin.gpudriven.ChunkRenderListGpuDrivenMixin",
                "org.aurora.borealium.mixin.gpudriven.LevelRendererGpuDrivenMixin"
        };
        for (int i = 0; i < required.length - 1; i++) {
            GpuDrivenCaps.markMixinApplied(required[i]);
            assertFalse(GpuDrivenCaps.isGpuDrivenActive(), "Must stay inactive until ALL required mixins apply");
            assertEquals(required.length - 1 - i, GpuDrivenCaps.missingRequiredMixins().size());
        }
        GpuDrivenCaps.markMixinApplied(required[required.length - 1]);
        assertTrue(GpuDrivenCaps.areRequiredMixinsApplied());
        assertTrue(GpuDrivenCaps.missingRequiredMixins().isEmpty());
        assertTrue(GpuDrivenCaps.isGpuDrivenActive());
    }

    @Test
    void liveFeatureBitToggleOffMutateOnPreservesSectionMetadataSync() {
        int savedBits = BorealiumServices.featureBits;
        try {
            // Opted in at startup (-Dborealium.gpuDrivenTerrain=true), live featureBits ON
            GpuDrivenCaps.setStartupOptInForTesting(true);
            GpuDrivenCaps.setPolydiumOverrideForTesting(false);
            GpuDrivenCaps.setIrisActiveOverrideForTesting(false);
            GpuDrivenCaps.setDrawIndirectCountForTesting(true);
            BorealiumServices.featureBits = BorealiumServices.BIT_ENABLED | BorealiumServices.BIT_VULKAN_HIZ;

            assertTrue(GpuDrivenCaps.shouldRequestDrawIndirectCountFeatureSet());
            assertTrue(GpuDrivenCaps.shouldTrackSectionMetadata());
            assertTrue(GpuDrivenCaps.isGpuDrivenActive());

            SectionMetadataAllocator alloc = GpuDrivenTerrainController.allocatorForTesting();
            int regionSlot = alloc.allocateRegionSlot();
            assertEquals(0, regionSlot);
            int slotMoved = alloc.upsertSection(
                    regionSlot, 0, 1, 0, 0, 0, 100, 0, 0L, 0x01,
                    16, 0, 0, 0, 0, 0, 0,
                    0.0f, 0.0f, 0.0f, 16.0f, 16.0f, 16.0f
            );
            int slotRemoved = alloc.upsertSection(
                    regionSlot, 0, 2, 1, 0, 0, 200, 0, 0L, 0x01,
                    16, 0, 0, 0, 0, 0, 0,
                    0.0f, 0.0f, 0.0f, 16.0f, 16.0f, 16.0f
            );
            assertTrue(slotMoved >= 0 && slotRemoved >= 0);

            int[] patchSlots = new int[16];
            int[] patchWords = new int[16 * SectionMetadataAllocator.WORDS_PER_SECTION];
            int initialFlushed = alloc.exportDirtyPatches(patchSlots, patchWords);
            assertEquals(2, initialFlushed);
            alloc.acknowledgeDirtyPatches(initialFlushed, patchSlots);
            assertEquals(0, alloc.dirtyCount());

            // Simulate F8 / config toggle / BorealiumBenchmark leg turning live featureBits OFF
            BorealiumServices.featureBits = 0;
            assertFalse(GpuDrivenCaps.isConfigEnabled());
            assertFalse(GpuDrivenCaps.isGpuDrivenActive());
            // Critical N2 invariant: device feature request & metadata tracking remain ON while opted in!
            assertTrue(GpuDrivenCaps.shouldRequestDrawIndirectCountFeatureSet());
            assertTrue(GpuDrivenCaps.shouldTrackSectionMetadata(),
                    "Live featureBits toggle must NOT pause section metadata tracking");

            // While toggled OFF: move section 1's baseVertex, remove section 2, add brand new section 3
            assertTrue(alloc.updateSectionBaseVertex(regionSlot, 0, 1, 9999));
            alloc.removeSection(regionSlot, 0, 2);
            int slotAdded = alloc.upsertSection(
                    regionSlot, 0, 3, 2, 0, 0, 3333, 0, 0L, 0x01,
                    24, 0, 0, 0, 0, 0, 0,
                    0.0f, 0.0f, 0.0f, 16.0f, 16.0f, 16.0f
            );
            assertTrue(slotAdded >= 0);

            // Toggle live featureBits back ON (no renderer reload occurred)
            BorealiumServices.featureBits = BorealiumServices.BIT_ENABLED | BorealiumServices.BIT_VULKAN_HIZ;
            assertTrue(GpuDrivenCaps.isGpuDrivenActive());
            assertTrue(GpuDrivenCaps.shouldTrackSectionMetadata());

            // Verify every mutation made while OFF is cleanly tracked and exported for GPU SSBO sync
            assertEquals(slotMoved, alloc.lookupGlobalSlot(regionSlot, 0, 1));
            assertEquals(-1, alloc.lookupGlobalSlot(regionSlot, 0, 2));
            assertEquals(slotAdded, alloc.lookupGlobalSlot(regionSlot, 0, 3));
            assertEquals(2, alloc.activeSectionCount());

            int resumedFlushed = alloc.exportDirtyPatches(patchSlots, patchWords);
            assertTrue(resumedFlushed >= 2, "Dirty queue must carry all off-period mutations");
            boolean sawUpdatedBaseVertex = false;
            boolean sawAddedSection = false;
            for (int i = 0; i < resumedFlushed; i++) {
                int wOff = i * SectionMetadataAllocator.WORDS_PER_SECTION;
                int baseVertex = patchWords[wOff + 4];
                int meta = patchWords[wOff + 3];
                boolean alive = (meta & GpuDrivenCullMath.META_ACTIVE_BIT) != 0;
                if (patchSlots[i] == slotMoved) {
                    assertTrue(alive);
                    assertEquals(9999, baseVertex, "Moved section must carry updated baseVertex");
                    sawUpdatedBaseVertex = true;
                }
                if (patchSlots[i] == slotAdded) {
                    assertTrue(alive);
                    assertEquals(3333, baseVertex, "New section added while off must be tracked");
                    sawAddedSection = true;
                }
            }
            assertTrue(sawUpdatedBaseVertex);
            assertTrue(sawAddedSection);
            alloc.acknowledgeDirtyPatches(resumedFlushed, patchSlots);

            // Contrast: opted-out user still pays zero tracking cost even if featureBits are ON
            GpuDrivenCaps.setStartupOptInForTesting(false);
            assertFalse(GpuDrivenCaps.shouldRequestDrawIndirectCountFeatureSet());
            assertFalse(GpuDrivenCaps.shouldTrackSectionMetadata());
            assertFalse(GpuDrivenCaps.isGpuDrivenActive());
        } finally {
            BorealiumServices.featureBits = savedBits;
        }
    }

    @Test
    void optedOutControllerNeverAllocatesHeavyBackingTables() {
        int savedBits = BorealiumServices.featureBits;
        try {
            BorealiumServices.featureBits = BorealiumServices.BIT_ENABLED | BorealiumServices.BIT_VULKAN_HIZ;
            GpuDrivenCaps.setStartupOptInForTesting(false);
            GpuDrivenCaps.setPolydiumOverrideForTesting(false);
            GpuDrivenCaps.setDrawIndirectCountForTesting(true);

            assertFalse(GpuDrivenTerrainController.areTablesAllocatedForTesting());
            GpuDrivenTerrainController.onSetupTerrain(null, false);
            GpuDrivenTerrainController.onPrepareChunkRendering(null, 0.0, 64.0, 0.0);
            assertFalse(GpuDrivenTerrainController.beginFramePrepare(null, null, null, null));
            GpuDrivenTerrainController.onEndWorldRender(null);
            GpuDrivenTerrainController.onWorldUnload();
            GpuDrivenTerrainController.onRegionDeleted(null);
            GpuDrivenTerrainController.onStorageDeleted(null);
            GpuDrivenTerrainController.onSectionVertexDataSet(null, 0);
            GpuDrivenTerrainController.onSectionRemoved(null, 0);
            GpuDrivenTerrainController.onStorageBufferResized(null);
            GpuDrivenTerrainController.onStorageVertexSegmentChanged(null, 0);

            assertFalse(GpuDrivenTerrainController.areTablesAllocatedForTesting(),
                    "Opted-out sessions must never allocate heavy metadata/scratch tables");
        } finally {
            BorealiumServices.featureBits = savedBits;
        }
    }

    @Test
    void cameraStateSerializesBothPrevAndCurrViewProjAndDetectsDiscontinuities() {
        GpuDrivenCameraState state = new GpuDrivenCameraState();
        Matrix4f proj70 = new Matrix4f().setPerspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 0.05f, 256.0f, true);
        Matrix4f proj70Rev = new Matrix4f().setPerspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 256.0f, 0.05f, true);
        Matrix4f proj20Zoom = new Matrix4f().setPerspective((float) Math.toRadians(20.0), 16.0f / 9.0f, 0.05f, 256.0f, true);
        Matrix4f view0 = new Matrix4f().identity();
        Matrix4f view1 = new Matrix4f().rotationY((float) Math.toRadians(5.0));
        int[] ubo = new int[GpuDrivenCullMath.CAMERA_UBO_WORDS];
        assertEquals(80, ubo.length);

        // Frame 0: no previous frame -> hizValid = 0
        state.onSetupTerrain(10.0f, 5.0f, false);
        assertTrue(state.onPrepareChunkRendering(proj70, view0, 100.25, 64.5, -50.75));
        assertTrue(state.isCurrentFrameReady());
        assertTrue(state.matchesCameraTransform(100, 64, -50, 0.25f, 0.5f, -0.75f));
        assertTrue(state.fillCameraUbo(ubo, true, true, 1920, 1080, 11, 500, GpuDrivenCullMath.MAX_TOTAL_DRAWS));
        assertFalse(state.wasLastHiZValid(), "Frame 0 must bypass prev-frame Hi-Z");
        assertEquals(0, ubo[67]); // prevCamBlockInt.w = hizValid
        assertEquals(500, ubo[76]); // sectionHighWater
        assertEquals(GpuDrivenCullMath.MAX_TOTAL_DRAWS, ubo[77]); // maxTotalDraws
        state.commitFrameAsPrevious(1920, 1080);

        // Frame 1: smooth small movement & rotation -> hizValid = 1, prevViewProj != currViewProj!
        state.onSetupTerrain(15.0f, 6.0f, false);
        assertTrue(state.onPrepareChunkRendering(proj70, view1, 101.0, 64.5, -50.5));
        assertTrue(state.fillCameraUbo(ubo, true, true, 1920, 1080, 11, 500, GpuDrivenCullMath.MAX_TOTAL_DRAWS));
        assertTrue(state.wasLastHiZValid(), "Smooth movement must enable prev-frame Hi-Z");
        assertEquals(1, ubo[67]);
        assertEquals(1920, ubo[72]);
        assertEquals(1080, ubo[73]);
        assertEquals(11, ubo[74]);
        assertEquals(0, ubo[75]); // standard-Z

        // Verify prevViewProj [24..39] == proj70 * view0 and currViewProj [40..55] == proj70 * view1
        float[] expPrev = new float[16];
        float[] expCurr = new float[16];
        new Matrix4f(proj70).mul(view0).get(expPrev);
        new Matrix4f(proj70).mul(view1).get(expCurr);
        for (int i = 0; i < 16; i++) {
            assertEquals(expPrev[i], Float.intBitsToFloat(ubo[24 + i]), 1e-6f);
            assertEquals(expCurr[i], Float.intBitsToFloat(ubo[40 + i]), 1e-6f);
        }
        state.commitFrameAsPrevious(1920, 1080);

        // Frame 2: Teleport > 8 blocks -> hizValid = 0!
        state.onSetupTerrain(15.0f, 6.0f, false);
        assertTrue(state.onPrepareChunkRendering(proj70, view1, 200.0, 64.5, -50.5));
        assertTrue(state.fillCameraUbo(ubo, true, true, 1920, 1080, 11, 500, GpuDrivenCullMath.MAX_TOTAL_DRAWS));
        assertFalse(state.wasLastHiZValid(), "Teleport must bypass prev-frame Hi-Z on frame 0");
        assertEquals(0, ubo[67]);
        state.commitFrameAsPrevious(1920, 1080);

        // Frame 3: Frame after teleport with small step -> recovers to hizValid = 1!
        state.onSetupTerrain(355.0f, 6.0f, false);
        assertTrue(state.onPrepareChunkRendering(proj70, view1, 200.5, 64.5, -50.5));
        assertEquals(20.0f, GpuDrivenCameraState.wrapDegreesDiff(355.0f, 15.0f), 1e-4f);
        assertTrue(state.fillCameraUbo(ubo, true, true, 1920, 1080, 11, 500, GpuDrivenCullMath.MAX_TOTAL_DRAWS));
        assertTrue(state.wasLastHiZValid(), "20-deg wrapped yaw turn must stay valid");
        state.commitFrameAsPrevious(1920, 1080);

        // Frame 4: Fast yaw spin across 360-deg wrap (355 -> 25 = 30 deg > 22 deg) -> bypass!
        state.onSetupTerrain(25.0f, 6.0f, false);
        assertTrue(state.onPrepareChunkRendering(proj70, view1, 200.5, 64.5, -50.5));
        assertTrue(state.fillCameraUbo(ubo, true, true, 1920, 1080, 11, 500, GpuDrivenCullMath.MAX_TOTAL_DRAWS));
        assertFalse(state.wasLastHiZValid(), "Fast yaw spin > 22 deg must bypass Hi-Z");
        state.commitFrameAsPrevious(1920, 1080);

        // Frame 5: Fast pitch spin (> 22 deg) -> bypass!
        state.onSetupTerrain(25.0f, 35.0f, false);
        assertTrue(state.onPrepareChunkRendering(proj70, view1, 200.5, 64.5, -50.5));
        assertTrue(state.fillCameraUbo(ubo, true, true, 1920, 1080, 11, 500, GpuDrivenCullMath.MAX_TOTAL_DRAWS));
        assertFalse(state.wasLastHiZValid(), "Fast pitch spin > 22 deg must bypass Hi-Z");
        state.commitFrameAsPrevious(1920, 1080);

        // Frame 6: Window resize -> bypass!
        state.onSetupTerrain(25.0f, 35.0f, false);
        assertTrue(state.onPrepareChunkRendering(proj70, view1, 200.5, 64.5, -50.5));
        assertTrue(state.fillCameraUbo(ubo, true, true, 2560, 1440, 12, 500, GpuDrivenCullMath.MAX_TOTAL_DRAWS));
        assertFalse(state.wasLastHiZValid(), "Framebuffer resize must bypass Hi-Z");
        state.commitFrameAsPrevious(2560, 1440);

        // Frame 7: Spyglass zoom / FOV jump (> 15%) -> bypass!
        state.onSetupTerrain(25.0f, 35.0f, false);
        assertTrue(state.onPrepareChunkRendering(proj20Zoom, view1, 200.5, 64.5, -50.5));
        assertTrue(state.fillCameraUbo(ubo, true, true, 2560, 1440, 12, 500, GpuDrivenCullMath.MAX_TOTAL_DRAWS));
        assertFalse(state.wasLastHiZValid(), "FOV jump > 15% must bypass Hi-Z");
        state.commitFrameAsPrevious(2560, 1440);

        // Frame 8: Depth convention flip (standard-Z -> reverse-Z) -> bypass!
        state.onSetupTerrain(25.0f, 35.0f, false);
        assertTrue(state.onPrepareChunkRendering(proj70Rev, view1, 200.5, 64.5, -50.5));
        assertTrue(state.fillCameraUbo(ubo, true, true, 2560, 1440, 12, 500, GpuDrivenCullMath.MAX_TOTAL_DRAWS));
        assertFalse(state.wasLastHiZValid(), "Depth convention flip must bypass Hi-Z");
        assertEquals(1, ubo[75]); // reverse-Z flag set

        // Frame 9: Debug captureFrustum -> current frame not ready (clean fallback)
        state.onSetupTerrain(25.0f, 35.0f, true);
        assertFalse(state.isCurrentFrameReady());
    }

    @Test
    void lazyUnloadedTargetClassDoesNotReportPostApplyFailure() {
        GpuDrivenCaps.enableMixinVerification();
        String[] appliedBeforeUpload = {
                "org.aurora.borealium.mixin.gpudriven.VulkanCommandEncoderGpuDrivenMixin",
                "org.aurora.borealium.mixin.gpudriven.VulkanRenderPassGpuDrivenMixin",
                "org.aurora.borealium.mixin.gpudriven.FrontendRenderPassGpuDrivenMixin",
                "org.aurora.borealium.mixin.gpudriven.VulkanGpuTextureGpuDrivenMixin",
                "org.aurora.borealium.mixin.gpudriven.DefaultChunkRendererGpuDrivenMixin",
                "org.aurora.borealium.mixin.gpudriven.SodiumWorldRendererGpuDrivenMixin",
                "org.aurora.borealium.mixin.gpudriven.RenderRegionGpuDrivenMixin",
                "org.aurora.borealium.mixin.gpudriven.RenderRegionManagerGpuDrivenMixin",
                "org.aurora.borealium.mixin.gpudriven.ChunkRenderListGpuDrivenMixin",
                "org.aurora.borealium.mixin.gpudriven.LevelRendererGpuDrivenMixin"
        };
        for (String m : appliedBeforeUpload) {
            GpuDrivenCaps.markMixinApplied(m);
        }

        // SectionRenderDataStorage is lazily loaded by Sodium on first chunk upload:
        // areRequiredMixinsApplied() stays false (never runs half-wired), but failedLoadedRequiredMixins() is EMPTY!
        assertFalse(GpuDrivenCaps.areRequiredMixinsApplied());
        assertEquals(java.util.List.of(".gpudriven.SectionRenderDataStorageGpuDrivenMixin"),
                GpuDrivenCaps.missingRequiredMixins());
        assertTrue(GpuDrivenCaps.failedLoadedRequiredMixins(
                cls -> !cls.endsWith(".SectionRenderDataStorage")).isEmpty(),
                "Lazily unloaded SectionRenderDataStorage must not trigger a spurious failure WARN");

        // Once loaded WITHOUT postApply succeeding, failedLoadedRequiredMixins() reports the genuine failure!
        assertEquals(java.util.List.of(".gpudriven.SectionRenderDataStorageGpuDrivenMixin"),
                GpuDrivenCaps.failedLoadedRequiredMixins(cls -> true));
    }

    @Test
    void cappedHiZDimensionsAndConservativeRationalReductionPreserveOcclusionSafety() {
        // Retina 3456x2234 -> 432x279 (9 mips, 64x fewer pixels than full-res 12-mip)
        assertEquals(432, GpuDrivenCullMath.computeHiZWidth(3456, 2234));
        assertEquals(279, GpuDrivenCullMath.computeHiZHeight(3456, 2234));
        assertEquals(9, GpuDrivenCullMath.computeMipCount(432, 279));

        // 1080p -> 480x270; 720p -> 320x180; <=512 stays 1:1
        assertEquals(480, GpuDrivenCullMath.computeHiZWidth(1920, 1080));
        assertEquals(270, GpuDrivenCullMath.computeHiZHeight(1920, 1080));
        assertEquals(320, GpuDrivenCullMath.computeHiZWidth(1280, 720));
        assertEquals(180, GpuDrivenCullMath.computeHiZHeight(1280, 720));
        assertEquals(256, GpuDrivenCullMath.computeHiZWidth(256, 144));
        assertEquals(144, GpuDrivenCullMath.computeHiZHeight(256, 144));

        // Adversarial single far-pixel hole in an odd-aspect 37x23 depth buffer reduced to 5x3:
        // Verify BOTH reverse-Z (min) and standard-Z (max) propagate the single far pixel into every
        // output texel whose UV span intersects it (zero missed holes -> zero false occlusion!).
        int srcW = 37, srcH = 23, dstW = 5, dstH = 3;
        for (boolean reverseZ : new boolean[]{true, false}) {
            float occluder = reverseZ ? 0.9f : 0.1f;
            float farHole = reverseZ ? 0.0f : 1.0f;
            for (int hy = 0; hy < srcH; hy++) {
                for (int hx = 0; hx < srcW; hx++) {
                    float[] depth = new float[srcW * srcH];
                    java.util.Arrays.fill(depth, occluder);
                    depth[hy * srcW + hx] = farHole;

                    float[] mip0 = GpuDrivenCullMath.reduceDepthToHiZMip0(depth, srcW, srcH, dstW, dstH, reverseZ);
                    // Every dst texel [gx/dstW, (gx+1)/dstW] overlapping [hx/srcW, (hx+1)/srcW] must see farHole
                    for (int gy = 0; gy < dstH; gy++) {
                        boolean overlapY = (long) gy * srcH < (long) (hy + 1) * dstH
                                && (long) (gy + 1) * srcH > (long) hy * dstH;
                        if (!overlapY) continue;
                        for (int gx = 0; gx < dstW; gx++) {
                            boolean overlapX = (long) gx * srcW < (long) (hx + 1) * dstW
                                    && (long) (gx + 1) * srcW > (long) hx * dstW;
                            if (!overlapX) continue;
                            assertEquals(farHole, mip0[gy * dstW + gx], 1e-6f,
                                    "Missed far hole (" + hx + "," + hy + ") in dst (" + gx + "," + gy + ") revZ=" + reverseZ);
                        }
                    }
                }
            }
        }
    }

    @Test
    void workloadThresholdsBypassSmallScenesAndPreventBoundaryOscillation() {
        assertEquals(1536, GpuDrivenTerrainController.DEFAULT_MIN_SECTIONS_FOR_GPU_DRIVEN);
        assertEquals(2048, GpuDrivenTerrainController.DEFAULT_MIN_SECTIONS_FOR_HIZ);

        // Small & normal scenes (including live M4 Max 6-region / 65-section scene):
        // bypass GPU-driven compute completely (0.0 ms/s drm-engine-compute)!
        assertFalse(GpuDrivenTerrainController.shouldEngageGpuDriven(8, false, 1536));
        assertFalse(GpuDrivenTerrainController.shouldEngageGpuDriven(65, false, 1536));
        assertFalse(GpuDrivenTerrainController.shouldEngageGpuDriven(1535, false, 1536));
        // Enters at >= 1536 sections
        assertTrue(GpuDrivenTerrainController.shouldEngageGpuDriven(1536, false, 1536));
        // Hysteresis deadband [1152..1535]: stays active while >= 1152 (zero frame-to-frame thrashing!)
        assertTrue(GpuDrivenTerrainController.shouldEngageGpuDriven(1535, true, 1536));
        assertTrue(GpuDrivenTerrainController.shouldEngageGpuDriven(1152, true, 1536));
        assertFalse(GpuDrivenTerrainController.shouldEngageGpuDriven(1151, true, 1536));

        // Mid-frame TBDR Hi-Z threshold (2048 enter / 1536 exit):
        assertFalse(GpuDrivenTerrainController.shouldEngageMidFrameHiZ(100, false, 2048));
        assertFalse(GpuDrivenTerrainController.shouldEngageMidFrameHiZ(2047, false, 2048));
        assertTrue(GpuDrivenTerrainController.shouldEngageMidFrameHiZ(2048, false, 2048));
        assertTrue(GpuDrivenTerrainController.shouldEngageMidFrameHiZ(1536, true, 2048));
        assertFalse(GpuDrivenTerrainController.shouldEngageMidFrameHiZ(1535, true, 2048));

        // Explicit 0 override allows immediate engagement for benchmarking
        assertTrue(GpuDrivenTerrainController.shouldEngageGpuDriven(1, false, 0));
        assertTrue(GpuDrivenTerrainController.shouldEngageMidFrameHiZ(1, false, 0));
    }

    @Test
    void workloadGateBypassHandsOffOcclusionOwnershipToSoftwareHiZ() {
        int savedBits = BorealiumServices.featureBits;
        try {
            assertTrue(BorealiumNative.ensureLoaded());
            GpuDrivenCaps.setStartupOptInForTesting(true);
            GpuDrivenCaps.setPolydiumOverrideForTesting(false);
            GpuDrivenCaps.setIrisActiveOverrideForTesting(false);
            GpuDrivenCaps.setDrawIndirectCountForTesting(true);
            SoftwareHiZController.resetForTesting();

            int bits = BorealiumServices.BIT_ENABLED
                    | BorealiumServices.BIT_VULKAN_HIZ
                    | BorealiumServices.BIT_P2_HIZ;
            BorealiumServices.featureBits = bits;

            // Before workload bypass: GPU-driven owns occlusion
            assertTrue(GpuDrivenTerrainController.isControllerReadyForFrame());
            assertEquals(BorealiumCullHooks.ActiveHiZMode.GPU_DRIVEN,
                    BorealiumCullHooks.selectActiveHiZMode(bits));
            assertFalse(SoftwareHiZController.isActiveForPrepare());

            // Workload gate bypass (< 1536 sections): immediately hands off to zero-compute Software Hi-Z!
            GpuDrivenTerrainController.setBypassedByWorkloadGateForTesting(true);
            assertFalse(GpuDrivenTerrainController.isControllerReadyForFrame());
            assertEquals(BorealiumCullHooks.ActiveHiZMode.SOFTWARE_ECORE,
                    BorealiumCullHooks.selectActiveHiZMode(bits));
            assertTrue(SoftwareHiZController.isActiveForPrepare());

            // Once scene grows >= 1536 sections and GPU-driven activates, ownership returns cleanly
            GpuDrivenTerrainController.setFrameActiveForTesting(true);
            assertTrue(GpuDrivenTerrainController.isControllerReadyForFrame());
            assertEquals(BorealiumCullHooks.ActiveHiZMode.GPU_DRIVEN,
                    BorealiumCullHooks.selectActiveHiZMode(bits));
            assertFalse(SoftwareHiZController.isActiveForPrepare());
        } finally {
            SoftwareHiZController.resetForTesting();
            BorealiumServices.featureBits = savedBits;
        }
    }
}
