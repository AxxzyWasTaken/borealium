package org.aurora.borealium.renderopt;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import org.aurora.borealium.vk2.DeferredClearTracker;
import org.aurora.borealium.vk2.ScopedBarrierTracker;
import org.aurora.borealium.vk2.VulkanCoreDispatch;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.lwjgl.util.shaderc.Shaderc;
import org.lwjgl.vulkan.KHRDynamicRenderingLocalRead;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VK14;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class TileLocalOitTest {

    @AfterEach
    void cleanupCaps() {
        TileLocalOitCaps.resetForTesting();
    }

    // =========================================================================
    // 1. Capability gating, RenderPearl FeatureSet & VK14/KHR dispatch fallback
    // =========================================================================

    @Test
    void renderPearlFeatureSetBuildsCleanlyWithExpectedExtension() {
        FeatureSet fs = TileLocalOitCaps.dynamicRenderingLocalReadFeatureSet();
        assertNotNull(fs);
        assertSame(fs, TileLocalOitCaps.dynamicRenderingLocalReadFeatureSet());
        assertTrue(fs.extensions().contains(KHRDynamicRenderingLocalRead.VK_KHR_DYNAMIC_RENDERING_LOCAL_READ_EXTENSION_NAME));
        assertEquals(1, fs.features().size());
    }

    @Test
    void deviceSupportEvaluationAndCoreVsKhrDispatchSelection() {
        // Vulkan 1.4 core preferred over KHR fallback
        assertEquals(VulkanCoreDispatch.DispatchPath.CORE, VulkanCoreDispatch.selectPath(0x1400L, 0x1200L));
        assertEquals(VulkanCoreDispatch.DispatchPath.KHR, VulkanCoreDispatch.selectPath(0L, 0x1200L));
        assertEquals(VulkanCoreDispatch.DispatchPath.UNAVAILABLE, VulkanCoreDispatch.selectPath(0L, 0L));

        assertTrue(TileLocalOitCaps.evaluateDeviceSupport(true, true, true, true, 8));
        assertTrue(TileLocalOitCaps.evaluateDeviceSupport(true, true, true, true, 2));
        assertFalse(TileLocalOitCaps.evaluateDeviceSupport(false, true, true, true, 8));
        assertFalse(TileLocalOitCaps.evaluateDeviceSupport(true, false, true, true, 8));
        assertFalse(TileLocalOitCaps.evaluateDeviceSupport(true, true, false, true, 8));
        assertFalse(TileLocalOitCaps.evaluateDeviceSupport(true, true, true, false, 8));
        assertFalse(TileLocalOitCaps.evaluateDeviceSupport(true, true, true, true, 1));
    }

    @Test
    void capabilityLatchesCustomShaderFlagsAndKillSwitchDisablePathTransparently() {
        assertFalse(TileLocalOitCaps.isDeviceSupported());
        assertFalse(TileLocalOitCaps.isUsable());

        TileLocalOitCaps.setDeviceSupportForTesting(true, true, 8, VK14.VK_API_VERSION_1_4);
        assertTrue(TileLocalOitCaps.isDeviceSupported());
        assertTrue(TileLocalOitCaps.isCompositeShaderVanilla());
        assertTrue(TileLocalOitCaps.isUsable());

        // Kill-switch off -> immediately unusable
        TileLocalOitCaps.setSyspropOverrideForTesting(Boolean.FALSE);
        assertFalse(TileLocalOitCaps.isSyspropEnabled());
        assertFalse(TileLocalOitCaps.isUsable());
        TileLocalOitCaps.setSyspropOverrideForTesting(Boolean.TRUE);
        assertTrue(TileLocalOitCaps.isUsable());

        // Resource-pack override of core/oit_composite.fsh or oit_sample.glsl disables tile-local path live
        TileLocalOitCaps.setCompositeShaderVanilla(false);
        assertFalse(TileLocalOitCaps.isCompositeShaderVanilla());
        assertFalse(TileLocalOitCaps.isUsable());
        TileLocalOitCaps.setCompositeShaderVanilla(true);
        assertTrue(TileLocalOitCaps.isUsable());

        TileLocalOitCaps.setOitSampleIncludeVanilla(false);
        assertFalse(TileLocalOitCaps.isCompositeShaderVanilla());
        assertFalse(TileLocalOitCaps.isUsable());
        TileLocalOitCaps.setOitSampleIncludeVanilla(true);
        assertTrue(TileLocalOitCaps.isUsable());

        // Incompatible pipeline latch
        TileLocalOitCaps.markIncompatiblePipeline("modded translucent pipeline");
        assertTrue(TileLocalOitCaps.isIncompatiblePipelineLatched());
        assertFalse(TileLocalOitCaps.isUsable());

        // Reset and check non-local read latch
        TileLocalOitCaps.resetForTesting();
        TileLocalOitCaps.setDeviceSupportForTesting(true, true, 8, VK12.VK_API_VERSION_1_2);
        TileLocalOitCaps.markNonLocalReadDetected("self-sampled mainColor");
        assertTrue(TileLocalOitCaps.isNonLocalReadLatched());
        assertFalse(TileLocalOitCaps.isUsable());

        // Reset and check runtime fallback latch
        TileLocalOitCaps.resetForTesting();
        TileLocalOitCaps.setDeviceSupportForTesting(true, true, 8, VK12.VK_API_VERSION_1_2);
        TileLocalOitCaps.tripRuntimeFallback("transient allocation failed");
        assertTrue(TileLocalOitCaps.isRuntimeFallbackLatched());
        assertFalse(TileLocalOitCaps.isUsable());

        // Device close clears state cleanly
        TileLocalOitCaps.onDeviceClosed();
        assertFalse(TileLocalOitCaps.isDeviceInitialized());
        assertFalse(TileLocalOitCaps.isDeviceSupported());
        assertFalse(TileLocalOitCaps.isRuntimeFallbackLatched());
        assertTrue(TileLocalOitCaps.isCompositeShaderVanilla());
    }

    // =========================================================================
    // 2. AGX3B (T6041 / G17P) tile-SRAM byte-budget math
    // =========================================================================

    @Test
    void agx3bMergedTwoAttachmentLayoutFitsComfortablyIn32x32TileSram() {
        TileLocalOitBudget.BudgetResult res = TileLocalOitBudget.evaluateMergedAccumulateComposite(1);
        assertSame(TileLocalOitBudget.MERGED_1X_BUDGET, res);
        assertTrue(res.fitsOnChip());
        assertFalse(res.spills());
        assertFalse(res.tileShrunkFrom32x32());
        assertEquals(2, res.attachmentCount());
        assertEquals(1, res.sampleCount());
        assertEquals(12, res.rawBytesPerSample());
        assertEquals(16, res.alignedBytesPerSample());
        assertEquals(120, res.maxBytesPerSampleForMsaa());
        assertEquals(TileLocalOitBudget.TileSize.TILE_32X32, res.tileSize());
        assertEquals(16_384, res.tileBytesUsed());
        assertEquals(32_768, res.tileSramCapacityBytes());
        assertEquals(0.5, res.sramUtilizationRatio(), 1e-9);
        assertArrayEquals(new int[] { 0, 4 }, res.attachmentOffsets());
        assertTrue(res.isEligibleForTileLocalOit(8, true));
        assertTrue(res.isEligibleForTileLocalOit(2, true));
        assertFalse(res.isEligibleForTileLocalOit(1, true));
    }

    @Test
    void agx3bMsaaAbove1xIsRejectedForTileLocalOit() {
        TileLocalOitBudget.BudgetResult msaa2 = TileLocalOitBudget.evaluateMergedAccumulateComposite(2);
        assertTrue(msaa2.fitsOnChip());
        assertFalse(msaa2.isEligibleForTileLocalOit(8, true));
        assertFalse(msaa2.isEligibleForTileLocalOit(8, false));
        assertEquals(64, msaa2.maxBytesPerSampleForMsaa());

        TileLocalOitBudget.BudgetResult msaa4 = TileLocalOitBudget.evaluateMergedAccumulateComposite(4);
        assertTrue(msaa4.fitsOnChip());
        assertFalse(msaa4.isEligibleForTileLocalOit(8, true));
        assertFalse(msaa4.isEligibleForTileLocalOit(8, false));
        assertEquals(32, msaa4.maxBytesPerSampleForMsaa());

        TileLocalOitBudget.BudgetResult msaa8 = TileLocalOitBudget.evaluateMergedAccumulateComposite(8);
        assertFalse(msaa8.fitsOnChip());
        assertTrue(msaa8.spills());
        assertFalse(msaa8.isEligibleForTileLocalOit(8, false));
    }

    @Test
    void agx3bReferenceLayoutsAndSpillThresholdsMatchHoneykrispTilebufferPacker() {
        // 4-att (main + accum + Coeff0 + Coeff1): 4 + 8 + 8 + 8 = 28 B raw -> 32 B/px -> exact 32x32 fit
        TileLocalOitBudget.BudgetResult fourAtt =
                TileLocalOitBudget.evaluate(TileLocalOitBudget.FOUR_ATTACHMENT_COEFF_LAYOUT, 1);
        assertTrue(fourAtt.fitsOnChip());
        assertFalse(fourAtt.tileShrunkFrom32x32());
        assertEquals(28, fourAtt.rawBytesPerSample());
        assertEquals(32, fourAtt.alignedBytesPerSample());
        assertEquals(TileLocalOitBudget.TileSize.TILE_32X32, fourAtt.tileSize());
        assertEquals(32_768, fourAtt.tileBytesUsed());
        assertTrue(fourAtt.isEligibleForTileLocalOit(8, true));

        // 6-att RG32F: 4 + 8 + 8 + 8 + 16 + 8 = 52 B raw -> 56 B/px -> shrinks to 32x16
        TileLocalOitBudget.BudgetResult sixRg32 =
                TileLocalOitBudget.evaluate(TileLocalOitBudget.SIX_ATTACHMENT_RG32F_LAYOUT, 1);
        assertTrue(sixRg32.fitsOnChip());
        assertTrue(sixRg32.tileShrunkFrom32x32());
        assertEquals(52, sixRg32.rawBytesPerSample());
        assertEquals(56, sixRg32.alignedBytesPerSample());
        assertEquals(TileLocalOitBudget.TileSize.TILE_32X16, sixRg32.tileSize());
        assertEquals(56 * 512, sixRg32.tileBytesUsed());
        assertFalse(sixRg32.isEligibleForTileLocalOit(8, true));
        assertTrue(sixRg32.isEligibleForTileLocalOit(8, false));

        // 6-att RGBA32F: 4 + 8 + 8 + 8 + 16 + 16 = 60 B raw -> 64 B/px -> shrinks to 32x16 exact fill
        TileLocalOitBudget.BudgetResult sixRgba32 =
                TileLocalOitBudget.evaluate(TileLocalOitBudget.SIX_ATTACHMENT_RGBA32F_LAYOUT, 1);
        assertTrue(sixRgba32.fitsOnChip());
        assertTrue(sixRgba32.tileShrunkFrom32x32());
        assertEquals(60, sixRgba32.rawBytesPerSample());
        assertEquals(64, sixRgba32.alignedBytesPerSample());
        assertEquals(TileLocalOitBudget.TileSize.TILE_32X16, sixRgba32.tileSize());
        assertEquals(32_768, sixRgba32.tileBytesUsed());

        // 16x16 regime: 7x RGBA32F (112 B/px) and exact 120 B/px cap (7x RGBA32F + 1x RGBA16F)
        TileLocalOitBudget.BudgetResult sevenRgba32 = TileLocalOitBudget.evaluate(List.of(
                TileLocalOitBudget.ColorAttachmentFormat.RGBA32_FLOAT,
                TileLocalOitBudget.ColorAttachmentFormat.RGBA32_FLOAT,
                TileLocalOitBudget.ColorAttachmentFormat.RGBA32_FLOAT,
                TileLocalOitBudget.ColorAttachmentFormat.RGBA32_FLOAT,
                TileLocalOitBudget.ColorAttachmentFormat.RGBA32_FLOAT,
                TileLocalOitBudget.ColorAttachmentFormat.RGBA32_FLOAT,
                TileLocalOitBudget.ColorAttachmentFormat.RGBA32_FLOAT), 1);
        assertTrue(sevenRgba32.fitsOnChip());
        assertEquals(112, sevenRgba32.alignedBytesPerSample());
        assertEquals(TileLocalOitBudget.TileSize.TILE_16X16, sevenRgba32.tileSize());

        TileLocalOitBudget.BudgetResult exact120 = TileLocalOitBudget.evaluate(List.of(
                TileLocalOitBudget.ColorAttachmentFormat.RGBA32_FLOAT,
                TileLocalOitBudget.ColorAttachmentFormat.RGBA32_FLOAT,
                TileLocalOitBudget.ColorAttachmentFormat.RGBA32_FLOAT,
                TileLocalOitBudget.ColorAttachmentFormat.RGBA32_FLOAT,
                TileLocalOitBudget.ColorAttachmentFormat.RGBA32_FLOAT,
                TileLocalOitBudget.ColorAttachmentFormat.RGBA32_FLOAT,
                TileLocalOitBudget.ColorAttachmentFormat.RGBA32_FLOAT,
                TileLocalOitBudget.ColorAttachmentFormat.RGBA16_FLOAT), 1);
        assertTrue(exact120.fitsOnChip());
        assertFalse(exact120.spills());
        assertEquals(120, exact120.alignedBytesPerSample());
        assertEquals(TileLocalOitBudget.TileSize.TILE_16X16, exact120.tileSize());

        // 8x RGBA32F = 128 B/px > AGX_MAX_ENCODABLE_BYTES_PER_SAMPLE (120) -> SPILL!
        TileLocalOitBudget.BudgetResult spill128 = TileLocalOitBudget.evaluate(List.of(
                TileLocalOitBudget.ColorAttachmentFormat.RGBA32_FLOAT,
                TileLocalOitBudget.ColorAttachmentFormat.RGBA32_FLOAT,
                TileLocalOitBudget.ColorAttachmentFormat.RGBA32_FLOAT,
                TileLocalOitBudget.ColorAttachmentFormat.RGBA32_FLOAT,
                TileLocalOitBudget.ColorAttachmentFormat.RGBA32_FLOAT,
                TileLocalOitBudget.ColorAttachmentFormat.RGBA32_FLOAT,
                TileLocalOitBudget.ColorAttachmentFormat.RGBA32_FLOAT,
                TileLocalOitBudget.ColorAttachmentFormat.RGBA32_FLOAT), 1);
        assertFalse(spill128.fitsOnChip());
        assertTrue(spill128.spills());
        assertEquals(TileLocalOitBudget.TileSize.SPILL, spill128.tileSize());
        assertFalse(spill128.isEligibleForTileLocalOit(8, false));

        // > 8 attachments exceeds AGX_MAX_COLOR_ATTACHMENTS
        TileLocalOitBudget.BudgetResult tooMany = TileLocalOitBudget.evaluate(List.of(
                TileLocalOitBudget.ColorAttachmentFormat.R8_UNORM,
                TileLocalOitBudget.ColorAttachmentFormat.R8_UNORM,
                TileLocalOitBudget.ColorAttachmentFormat.R8_UNORM,
                TileLocalOitBudget.ColorAttachmentFormat.R8_UNORM,
                TileLocalOitBudget.ColorAttachmentFormat.R8_UNORM,
                TileLocalOitBudget.ColorAttachmentFormat.R8_UNORM,
                TileLocalOitBudget.ColorAttachmentFormat.R8_UNORM,
                TileLocalOitBudget.ColorAttachmentFormat.R8_UNORM,
                TileLocalOitBudget.ColorAttachmentFormat.R8_UNORM), 1);
        assertFalse(tooMany.fitsOnChip());
        assertTrue(tooMany.spills());
    }

    @Test
    void agx3bDescendingAlignmentPackingAndDramSavingsEstimate() {
        // R8 (align 1), RGBA16F (align 2), RGBA8 (align 4) -> packed as RGBA8@0, RGBA16F@4, R8@12
        TileLocalOitBudget.BudgetResult packed = TileLocalOitBudget.evaluate(List.of(
                TileLocalOitBudget.ColorAttachmentFormat.R8_UNORM,
                TileLocalOitBudget.ColorAttachmentFormat.RGBA16_FLOAT,
                TileLocalOitBudget.ColorAttachmentFormat.RGBA8_UNORM), 1);
        assertTrue(packed.fitsOnChip());
        assertArrayEquals(new int[] { 12, 4, 0 }, packed.attachmentOffsets());
        assertEquals(13, packed.rawBytesPerSample());
        assertEquals(16, packed.alignedBytesPerSample());

        // M4 Max 16" native panel 3456 x 2234 x 32 B/px = 247,062,528 B/frame (~235.6 MiB/frame)
        assertEquals(247_062_528L, TileLocalOitBudget.estimateDramBytesSavedPerFrame(3456, 2234));
        assertEquals(0L, TileLocalOitBudget.estimateDramBytesSavedPerFrame(0, 1080));
        assertEquals(0L, TileLocalOitBudget.estimateDramBytesSavedPerFrame(1920, -1));
    }

    // =========================================================================
    // 3. Attachment location / input-index remapping, barriers & VUID checks
    // =========================================================================

    @Test
    void subphaseMappingsBarriersAndTransientUsageSatisfyVulkanSpecVuids() {
        assertTrue(TileLocalOitMapping.ACCUMULATE_MAPPING.isSpecValid());
        assertArrayEquals(
                new int[] { TileLocalOitMapping.UNUSED, 0 },
                TileLocalOitMapping.ACCUMULATE_MAPPING.colorAttachmentLocationsCopy());
        assertEquals(TileLocalOitMapping.UNUSED, TileLocalOitMapping.ACCUMULATE_MAPPING.locationAt(0));
        assertEquals(0, TileLocalOitMapping.ACCUMULATE_MAPPING.locationAt(1));
        assertArrayEquals(
                new int[] { TileLocalOitMapping.UNUSED, TileLocalOitMapping.UNUSED },
                TileLocalOitMapping.ACCUMULATE_MAPPING.colorAttachmentInputIndicesCopy());
        assertEquals(TileLocalOitMapping.UNUSED, TileLocalOitMapping.ACCUMULATE_MAPPING.inputIndexAt(0));
        assertEquals(TileLocalOitMapping.UNUSED, TileLocalOitMapping.ACCUMULATE_MAPPING.inputIndexAt(1));
        assertEquals(TileLocalOitMapping.UNUSED, TileLocalOitMapping.ACCUMULATE_MAPPING.depthInputAttachmentIndex());
        assertEquals(TileLocalOitMapping.UNUSED, TileLocalOitMapping.ACCUMULATE_MAPPING.stencilInputAttachmentIndex());

        assertTrue(TileLocalOitMapping.COMPOSITE_MAPPING.isSpecValid());
        assertArrayEquals(
                new int[] { 0, TileLocalOitMapping.UNUSED },
                TileLocalOitMapping.COMPOSITE_MAPPING.colorAttachmentLocationsCopy());
        assertEquals(0, TileLocalOitMapping.COMPOSITE_MAPPING.locationAt(0));
        assertEquals(TileLocalOitMapping.UNUSED, TileLocalOitMapping.COMPOSITE_MAPPING.locationAt(1));
        assertArrayEquals(
                new int[] { TileLocalOitMapping.UNUSED, 0 },
                TileLocalOitMapping.COMPOSITE_MAPPING.colorAttachmentInputIndicesCopy());
        assertEquals(TileLocalOitMapping.UNUSED, TileLocalOitMapping.COMPOSITE_MAPPING.inputIndexAt(0));
        assertEquals(0, TileLocalOitMapping.COMPOSITE_MAPPING.inputIndexAt(1));
        assertEquals(TileLocalOitMapping.UNUSED, TileLocalOitMapping.COMPOSITE_MAPPING.depthInputAttachmentIndex());
        assertEquals(TileLocalOitMapping.UNUSED, TileLocalOitMapping.COMPOSITE_MAPPING.stencilInputAttachmentIndex());

        // Defensive copy check
        int[] mutated = TileLocalOitMapping.COMPOSITE_MAPPING.colorAttachmentLocationsCopy();
        mutated[0] = 99;
        assertEquals(0, TileLocalOitMapping.COMPOSITE_MAPPING.colorAttachmentLocationsCopy()[0]);

        // Negative VUID checks on SubphaseMapping
        assertFalse(new TileLocalOitMapping.SubphaseMapping(
                "dup-loc", new int[] { 0, 0 }, new int[] { TileLocalOitMapping.UNUSED, TileLocalOitMapping.UNUSED },
                TileLocalOitMapping.UNUSED, TileLocalOitMapping.UNUSED).isSpecValid());
        assertFalse(new TileLocalOitMapping.SubphaseMapping(
                "dup-input", new int[] { 0, 1 }, new int[] { 0, 0 },
                TileLocalOitMapping.UNUSED, TileLocalOitMapping.UNUSED).isSpecValid());
        assertFalse(new TileLocalOitMapping.SubphaseMapping(
                "depth-input-collision", new int[] { 0, TileLocalOitMapping.UNUSED },
                new int[] { TileLocalOitMapping.UNUSED, 0 }, 0, TileLocalOitMapping.UNUSED).isSpecValid());
        assertFalse(new TileLocalOitMapping.SubphaseMapping(
                "neg-loc", new int[] { -2, 0 }, new int[] { TileLocalOitMapping.UNUSED, TileLocalOitMapping.UNUSED },
                TileLocalOitMapping.UNUSED, TileLocalOitMapping.UNUSED).isSpecValid());
        assertFalse(new TileLocalOitMapping.SubphaseMapping(
                "len-mismatch", new int[] { 0 }, new int[] { 0, 1 },
                TileLocalOitMapping.UNUSED, TileLocalOitMapping.UNUSED).isSpecValid());

        // Exact BY_REGION_BIT in-pass barrier for Honeykrisp on-chip local_read
        TileLocalOitMapping.BarrierSpec b = TileLocalOitMapping.IN_PASS_LOCAL_READ_BARRIER;
        assertTrue(b.isByRegion());
        assertEquals(VK13.VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT, b.srcStageMask());
        assertEquals(VK13.VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT, b.srcAccessMask());
        assertEquals(VK13.VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT, b.dstStageMask());
        assertEquals(VK13.VK_ACCESS_2_INPUT_ATTACHMENT_READ_BIT, b.dstAccessMask());

        // Pre-pass transient barrier: WAW (src WRITE -> dst READ|WRITE) + WAR (FRAGMENT_SHADER -> COLOR_ATTACHMENT_OUTPUT)
        TileLocalOitMapping.BarrierSpec pre = TileLocalOitMapping.PRE_PASS_TRANSIENT_BARRIER;
        assertFalse(pre.isByRegion());
        assertEquals(
                VK13.VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT
                        | VK13.VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT,
                pre.srcStageMask());
        assertEquals(VK13.VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT, pre.srcAccessMask());
        assertEquals(VK13.VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT, pre.dstStageMask());
        assertEquals(
                VK13.VK_ACCESS_2_COLOR_ATTACHMENT_READ_BIT | VK13.VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT,
                pre.dstAccessMask());

        // VUID-VkImageCreateInfo-usage-00963 transient image usage rules
        assertTrue(TileLocalOitMapping.isValidTransientImageUsage(TileLocalOitMapping.TRANSIENT_IMAGE_USAGE));
        assertFalse(TileLocalOitMapping.isValidTransientImageUsage(
                TileLocalOitMapping.TRANSIENT_IMAGE_USAGE | VK10.VK_IMAGE_USAGE_SAMPLED_BIT));
        assertFalse(TileLocalOitMapping.isValidTransientImageUsage(
                TileLocalOitMapping.TRANSIENT_IMAGE_USAGE | VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT));
        assertFalse(TileLocalOitMapping.isValidTransientImageUsage(
                TileLocalOitMapping.TRANSIENT_IMAGE_USAGE | VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT));
        assertFalse(TileLocalOitMapping.isValidTransientImageUsage(
                VK10.VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK10.VK_IMAGE_USAGE_INPUT_ATTACHMENT_BIT));

        // Self-sampling non-local read detector
        assertTrue(TileLocalOitMapping.isForbiddenSelfSampleInPass(0x100L, 0x100L, 0x200L));
        assertTrue(TileLocalOitMapping.isForbiddenSelfSampleInPass(0x200L, 0x100L, 0x200L));
        assertFalse(TileLocalOitMapping.isForbiddenSelfSampleInPass(0x300L, 0x100L, 0x200L));
        assertFalse(TileLocalOitMapping.isForbiddenSelfSampleInPass(0L, 0x100L, 0x200L));
    }

    @Test
    void targetedPrePassFlushPreservesUnrelatedDeferredClearsLikeEntityOutline() {
        long mainColor = 0x10L;
        long mainDepth = 0x20L;
        long coeff0 = 0x30L;
        long coeff1 = 0x40L;
        long depthBounds = 0x50L;
        long unusedAccum = 0x60L;
        long entityOutline = 0x70L;

        DeferredClearTracker tracker = new DeferredClearTracker();
        tracker.recordColorClear(mainColor, "mainColor", 0f, 0f, 0f, 1f);
        tracker.recordDepthClear(mainDepth, "mainDepth", 0.0);
        tracker.recordColorClear(coeff0, "coeff0", 0f, 0f, 0f, 0f);
        tracker.recordColorClear(coeff1, "coeff1", 0f, 0f, 0f, 0f);
        tracker.recordColorClear(depthBounds, "depthBounds", -Float.MAX_VALUE, 0f, 0f, 0f);
        tracker.recordColorClear(unusedAccum, "unusedAccum", 0f, 0f, 0f, 0f);
        tracker.recordColorClear(entityOutline, "entityOutline", 0f, 0f, 0f, 0f);

        List<Long> flushed = new ArrayList<>();
        DeferredClearTracker.ClearFlusher flusher =
                (img, tex, isDepth, r, g, b, a, depth) -> flushed.add(img);

        // Mirrors VulkanCommandEncoderVk2Mixin.vk2$tryBeginTileLocalOitPass
        tracker.flushImage(mainColor, flusher);
        tracker.flushImage(mainDepth, flusher);
        tracker.flushImage(coeff0, flusher);
        tracker.flushImage(coeff1, flusher);
        tracker.flushImage(depthBounds, flusher);
        tracker.discardImage(unusedAccum);

        assertEquals(List.of(mainColor, mainDepth, coeff0, coeff1, depthBounds), flushed);
        assertFalse(tracker.hasPendingClear(unusedAccum));
        assertTrue(tracker.hasPendingClear(entityOutline),
                "Unrelated deferred clear (e.g. entityOutline) MUST remain deferred for LOAD_OP_CLEAR folding");
        assertEquals(1, tracker.pendingCount());
    }

    @Test
    void postPassScopedBarrierTrackingMarksStoredMainDepthDirtyForSampledReadAndClear() {
        long mainColor = 0x101L;
        long mainDepth = 0x202L;

        ScopedBarrierTracker barriers = new ScopedBarrierTracker();
        barriers.afterRenderPass(new long[] { mainColor }, 1, mainDepth);

        // Next pass attaching mainColor while sampling mainDepth MUST see mainDepth as dirty
        assertTrue(barriers.isAttachmentDirtyForShaderRead(mainDepth),
                "mainDepth stored with STORE_OP_STORE must be marked dirty for subsequent sampled reads");
        assertTrue(barriers.computeFlushDirtyAttachmentForSampledRead(false),
                "Flushing dirty attachments for sampled read must emit barrier covering mainDepth");

        // Standalone clear of mainDepth after tile-local pass MUST emit a WAW barrier
        ScopedBarrierTracker barriers2 = new ScopedBarrierTracker();
        barriers2.afterRenderPass(new long[] { mainColor }, 1, mainDepth);
        assertTrue(barriers2.computeBeforeStandaloneClear(mainDepth, false),
                "Standalone clear of mainDepth after STORE_OP_STORE must emit WAW barrier");
    }

    // =========================================================================
    // 4. Per-frame planner & complete bailout matrix
    // =========================================================================

    private static TileLocalOitPlanner.PlanInput validInput() {
        return new TileLocalOitPlanner.PlanInput(
                true, true, false, false, true, false, false, false,
                true, true, false, false, false, true, false,
                2, 1, 8,
                GpuFormat.RGBA8_UNORM, GpuFormat.RGBA16_FLOAT, GpuFormat.D32_FLOAT,
                1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080,
                true);
    }

    @Test
    void plannerAcceptsAllEligibleConfigurations() {
        // Terrain + features (Sodium)
        TileLocalOitPlanner.Decision d1 = TileLocalOitPlanner.plan(validInput());
        assertTrue(d1.eligible());
        assertEquals(TileLocalOitPlanner.BailoutReason.NONE, d1.bailoutReason());
        assertNotNull(d1.budget());
        assertEquals(TileLocalOitBudget.TileSize.TILE_32X32, d1.budget().tileSize());

        // Features-only (even if sodiumChunks == false, since runTerrain == false)
        TileLocalOitPlanner.PlanInput base = validInput();
        TileLocalOitPlanner.Decision featuresOnly = TileLocalOitPlanner.plan(new TileLocalOitPlanner.PlanInput(
                base.enabled(), base.deviceSupported(), base.polydiumActive(), base.irisActive(),
                base.compositeShaderVanilla(),
                base.incompatiblePipelineLatched(), base.nonLocalReadLatched(), base.runtimeFallbackLatched(),
                false, true, false, false, false, false, false,
                2, 1, 8, base.mainColorFormat(), base.accumulateFormat(), base.mainDepthFormat(),
                1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, true));
        assertTrue(featuresOnly.eligible());

        // Terrain + features + Fast Path B flat clouds sharing mainDepth
        TileLocalOitPlanner.Decision fastClouds = TileLocalOitPlanner.plan(new TileLocalOitPlanner.PlanInput(
                base.enabled(), base.deviceSupported(), base.polydiumActive(), base.irisActive(),
                base.compositeShaderVanilla(),
                base.incompatiblePipelineLatched(), base.nonLocalReadLatched(), base.runtimeFallbackLatched(),
                true, true, true, true, false, true, false,
                2, 1, 8, base.mainColorFormat(), base.accumulateFormat(), base.mainDepthFormat(),
                1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, true));
        assertTrue(fastClouds.eligible());
    }

    @Test
    void plannerCoversEverySoundnessBailoutReason() {
        TileLocalOitPlanner.PlanInput b = validInput();

        assertEquals(TileLocalOitPlanner.BailoutReason.DISABLED,
                TileLocalOitPlanner.plan(null).bailoutReason());
        assertEquals(TileLocalOitPlanner.BailoutReason.DISABLED,
                TileLocalOitPlanner.plan(new TileLocalOitPlanner.PlanInput(
                        false, b.deviceSupported(), b.polydiumActive(), b.irisActive(), b.compositeShaderVanilla(),
                        b.incompatiblePipelineLatched(), b.nonLocalReadLatched(), b.runtimeFallbackLatched(),
                        b.runTerrain(), b.runFeatures(), b.runClouds(), b.useMainDepthForFastClouds(),
                        b.runWaterMask(), b.sodiumChunks(), b.anyPostEffectReadsMainDepth(),
                        b.transmittanceTargetCount(), b.sampleCount(), b.maxColorAttachments(),
                        b.mainColorFormat(), b.accumulateFormat(), b.mainDepthFormat(),
                        1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, true)).bailoutReason());

        assertEquals(TileLocalOitPlanner.BailoutReason.POLYDIUM_ACTIVE,
                TileLocalOitPlanner.plan(new TileLocalOitPlanner.PlanInput(
                        true, true, true, false, true, false, false, false,
                        true, true, false, false, false, true, false,
                        2, 1, 8, b.mainColorFormat(), b.accumulateFormat(), b.mainDepthFormat(),
                        1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, true)).bailoutReason());

        assertEquals(TileLocalOitPlanner.BailoutReason.IRIS_ACTIVE,
                TileLocalOitPlanner.plan(new TileLocalOitPlanner.PlanInput(
                        true, true, false, true, true, false, false, false,
                        true, true, false, false, false, true, false,
                        2, 1, 8, b.mainColorFormat(), b.accumulateFormat(), b.mainDepthFormat(),
                        1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, true)).bailoutReason());

        assertEquals(TileLocalOitPlanner.BailoutReason.CUSTOM_COMPOSITE_SHADER,
                TileLocalOitPlanner.plan(new TileLocalOitPlanner.PlanInput(
                        true, true, false, false, false, false, false, false,
                        true, true, false, false, false, true, false,
                        2, 1, 8, b.mainColorFormat(), b.accumulateFormat(), b.mainDepthFormat(),
                        1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, true)).bailoutReason());

        assertEquals(TileLocalOitPlanner.BailoutReason.UNSUPPORTED_DEVICE,
                TileLocalOitPlanner.plan(new TileLocalOitPlanner.PlanInput(
                        true, false, false, false, true, false, false, false,
                        true, true, false, false, false, true, false,
                        2, 1, 8, b.mainColorFormat(), b.accumulateFormat(), b.mainDepthFormat(),
                        1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, true)).bailoutReason());

        assertEquals(TileLocalOitPlanner.BailoutReason.INCOMPATIBLE_PIPELINE,
                TileLocalOitPlanner.plan(new TileLocalOitPlanner.PlanInput(
                        true, true, false, false, true, true, false, false,
                        true, true, false, false, false, true, false,
                        2, 1, 8, b.mainColorFormat(), b.accumulateFormat(), b.mainDepthFormat(),
                        1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, true)).bailoutReason());

        assertEquals(TileLocalOitPlanner.BailoutReason.NON_LOCAL_READ_DETECTED,
                TileLocalOitPlanner.plan(new TileLocalOitPlanner.PlanInput(
                        true, true, false, false, true, false, true, false,
                        true, true, false, false, false, true, false,
                        2, 1, 8, b.mainColorFormat(), b.accumulateFormat(), b.mainDepthFormat(),
                        1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, true)).bailoutReason());

        assertEquals(TileLocalOitPlanner.BailoutReason.RUNTIME_FALLBACK_LATCHED,
                TileLocalOitPlanner.plan(new TileLocalOitPlanner.PlanInput(
                        true, true, false, false, true, false, false, true,
                        true, true, false, false, false, true, false,
                        2, 1, 8, b.mainColorFormat(), b.accumulateFormat(), b.mainDepthFormat(),
                        1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, true)).bailoutReason());

        assertEquals(TileLocalOitPlanner.BailoutReason.NO_WORK,
                TileLocalOitPlanner.plan(new TileLocalOitPlanner.PlanInput(
                        true, true, false, false, true, false, false, false,
                        false, false, false, false, false, true, false,
                        2, 1, 8, b.mainColorFormat(), b.accumulateFormat(), b.mainDepthFormat(),
                        1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, true)).bailoutReason());

        assertEquals(TileLocalOitPlanner.BailoutReason.POST_EFFECT_READS_MAIN_DEPTH,
                TileLocalOitPlanner.plan(new TileLocalOitPlanner.PlanInput(
                        true, true, false, false, true, false, false, false,
                        true, true, false, false, false, true, true,
                        2, 1, 8, b.mainColorFormat(), b.accumulateFormat(), b.mainDepthFormat(),
                        1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, true)).bailoutReason());

        assertEquals(TileLocalOitPlanner.BailoutReason.WATER_MASK_SPLIT,
                TileLocalOitPlanner.plan(new TileLocalOitPlanner.PlanInput(
                        true, true, false, false, true, false, false, false,
                        true, true, false, false, true, true, false,
                        2, 1, 8, b.mainColorFormat(), b.accumulateFormat(), b.mainDepthFormat(),
                        1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, true)).bailoutReason());

        assertEquals(TileLocalOitPlanner.BailoutReason.SEPARATE_CLOUD_DEPTH,
                TileLocalOitPlanner.plan(new TileLocalOitPlanner.PlanInput(
                        true, true, false, false, true, false, false, false,
                        true, true, true, false, false, true, false,
                        2, 1, 8, b.mainColorFormat(), b.accumulateFormat(), b.mainDepthFormat(),
                        1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, true)).bailoutReason());

        assertEquals(TileLocalOitPlanner.BailoutReason.NON_SODIUM_TERRAIN,
                TileLocalOitPlanner.plan(new TileLocalOitPlanner.PlanInput(
                        true, true, false, false, true, false, false, false,
                        true, false, false, false, false, false, false,
                        2, 1, 8, b.mainColorFormat(), b.accumulateFormat(), b.mainDepthFormat(),
                        1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, true)).bailoutReason());

        assertEquals(TileLocalOitPlanner.BailoutReason.UNSUPPORTED_TRANSMITTANCE_COUNT,
                TileLocalOitPlanner.plan(new TileLocalOitPlanner.PlanInput(
                        true, true, false, false, true, false, false, false,
                        true, true, false, false, false, true, false,
                        3, 1, 8, b.mainColorFormat(), b.accumulateFormat(), b.mainDepthFormat(),
                        1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, true)).bailoutReason());

        assertEquals(TileLocalOitPlanner.BailoutReason.MSAA_UNSUPPORTED,
                TileLocalOitPlanner.plan(new TileLocalOitPlanner.PlanInput(
                        true, true, false, false, true, false, false, false,
                        true, true, false, false, false, true, false,
                        2, 4, 8, b.mainColorFormat(), b.accumulateFormat(), b.mainDepthFormat(),
                        1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, true)).bailoutReason());

        assertEquals(TileLocalOitPlanner.BailoutReason.INVALID_ATTACHMENTS,
                TileLocalOitPlanner.plan(new TileLocalOitPlanner.PlanInput(
                        true, true, false, false, true, false, false, false,
                        true, true, false, false, false, true, false,
                        2, 1, 8, GpuFormat.RGBA16_FLOAT, b.accumulateFormat(), b.mainDepthFormat(),
                        1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, true)).bailoutReason());

        assertEquals(TileLocalOitPlanner.BailoutReason.INVALID_ATTACHMENTS,
                TileLocalOitPlanner.plan(new TileLocalOitPlanner.PlanInput(
                        true, true, false, false, true, false, false, false,
                        true, true, false, false, false, true, false,
                        2, 1, 8, b.mainColorFormat(), b.accumulateFormat(), b.mainDepthFormat(),
                        1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, false)).bailoutReason());

        assertEquals(TileLocalOitPlanner.BailoutReason.DIMENSION_MISMATCH,
                TileLocalOitPlanner.plan(new TileLocalOitPlanner.PlanInput(
                        true, true, false, false, true, false, false, false,
                        true, true, false, false, false, true, false,
                        2, 1, 8, b.mainColorFormat(), b.accumulateFormat(), b.mainDepthFormat(),
                        1920, 1080, 1920, 1080, 1920, 1080, 960, 540, 1920, 1080, true)).bailoutReason());

        assertEquals(TileLocalOitPlanner.BailoutReason.TILE_BUDGET_EXCEEDED,
                TileLocalOitPlanner.plan(new TileLocalOitPlanner.PlanInput(
                        true, true, false, false, true, false, false, false,
                        true, true, false, false, false, true, false,
                        2, 1, 1, b.mainColorFormat(), b.accumulateFormat(), b.mainDepthFormat(),
                        1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, 1920, 1080, true)).bailoutReason());
    }

    // =========================================================================
    // 5. Real GLSL 450 -> SPIR-V compilation, spirv-val & spirv-dis invariants
    // =========================================================================

    @Test
    void localReadCompositeShadersCompileToValidSpirvAndSatisfyHoneykrispInvariants() throws Exception {
        byte[] vertSpv = TileLocalOitShaderSource.compileGlslToSpirv(
                TileLocalOitShaderSource.VERTEX_GLSL_450,
                Shaderc.shaderc_glsl_vertex_shader,
                "borealium_oit_composite_local_read.vsh");
        byte[] fragSpv = TileLocalOitShaderSource.compileGlslToSpirv(
                TileLocalOitShaderSource.FRAGMENT_GLSL_450,
                Shaderc.shaderc_glsl_fragment_shader,
                "borealium_oit_composite_local_read.fsh");

        assertValidSpirvHeader(vertSpv);
        assertValidSpirvHeader(fragSpv);

        Path tmpDir = Files.createTempDirectory("borealium-tile-oit-spv-test");
        try {
            Path vertFile = tmpDir.resolve("composite.vert.spv");
            Path fragFile = tmpDir.resolve("composite.frag.spv");
            Files.write(vertFile, vertSpv);
            Files.write(fragFile, fragSpv);

            if (isToolAvailable("spirv-val")) {
                runToolOrFail("spirv-val", "--target-env", "vulkan1.2", vertFile.toString());
                runToolOrFail("spirv-val", "--target-env", "vulkan1.2", fragFile.toString());
            }

            if (isToolAvailable("spirv-dis")) {
                String fragAsm = runToolOrFail("spirv-dis", fragFile.toString());
                assertTrue(fragAsm.contains("OpCapability InputAttachment"),
                        "Expected OpCapability InputAttachment in fragment SPIR-V:\n" + fragAsm);
                assertTrue(fragAsm.contains("SubpassData"),
                        "Expected SubpassData image dim in fragment SPIR-V:\n" + fragAsm);
                assertTrue(fragAsm.contains("InputAttachmentIndex 0"),
                        "Expected InputAttachmentIndex 0 decoration in fragment SPIR-V:\n" + fragAsm);
                assertTrue(fragAsm.contains("OpImageRead"),
                        "Expected OpImageRead (subpassLoad) in fragment SPIR-V:\n" + fragAsm);
                assertFalse(fragAsm.contains("FragDepth"),
                        "Tile-local composite MUST NOT write gl_FragDepth (breaks Honeykrisp on-chip local_read):\n" + fragAsm);
                assertFalse(fragAsm.contains("OpTypeFloat 16"),
                        "Tile-local composite MUST remain strictly FP32:\n" + fragAsm);
                assertFalse(fragAsm.contains("OpKill"),
                        "Tile-local composite MUST NOT emit OpKill (forces Honeykrisp local_read DRAM split):\n" + fragAsm);
                assertFalse(fragAsm.contains("OpDemoteToHelperInvocation"),
                        "Tile-local composite MUST NOT emit OpDemoteToHelperInvocation (forces Honeykrisp local_read DRAM split):\n" + fragAsm);
                assertFalse(fragAsm.contains("OpTerminateInvocation"),
                        "Tile-local composite MUST NOT emit OpTerminateInvocation (forces Honeykrisp local_read DRAM split):\n" + fragAsm);
            }

            // Cross-check independently with glslc if present
            if (isToolAvailable("glslc")) {
                Path glslVert = tmpDir.resolve("composite.vert");
                Path glslFrag = tmpDir.resolve("composite.frag");
                Path glslcVertSpv = tmpDir.resolve("glslc.vert.spv");
                Path glslcFragSpv = tmpDir.resolve("glslc.frag.spv");
                Files.writeString(glslVert, TileLocalOitShaderSource.VERTEX_GLSL_450, StandardCharsets.UTF_8);
                Files.writeString(glslFrag, TileLocalOitShaderSource.FRAGMENT_GLSL_450, StandardCharsets.UTF_8);
                runToolOrFail("glslc", "--target-env=vulkan1.2", "-Werror", "-o", glslcVertSpv.toString(), glslVert.toString());
                runToolOrFail("glslc", "--target-env=vulkan1.2", "-Werror", "-o", glslcFragSpv.toString(), glslFrag.toString());
                if (isToolAvailable("spirv-val")) {
                    runToolOrFail("spirv-val", "--target-env", "vulkan1.2", glslcVertSpv.toString());
                    runToolOrFail("spirv-val", "--target-env", "vulkan1.2", glslcFragSpv.toString());
                }
            }
        } finally {
            try (var stream = Files.walk(tmpDir)) {
                stream.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (Exception ignored) {
                    }
                });
            }
        }
    }

    // =========================================================================
    // 6. Haar wavelet rank-2 composite parity against vanilla oit_composite.fsh
    // =========================================================================

    @Test
    void rank2HaarCompositeMatchesVanillaAcrossTranslucentOpaqueAdditiveAndEmptyPixels() {
        // 1. Empty pixel -> zero premultiplied no-op under ONE / ONE_MINUS_SRC_ALPHA (no discard)
        TileLocalOitShaderSource.CompositePixel empty =
                TileLocalOitShaderSource.evaluateRank2Composite(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f);
        assertTrue(empty.earlyOutNoOp());
        assertEquals(0.0f, empty.r(), 0.0f);
        assertEquals(0.0f, empty.g(), 0.0f);
        assertEquals(0.0f, empty.b(), 0.0f);
        assertEquals(0.0f, empty.a(), 0.0f);
        // Verify premultiplied blend identity: out = src * 1 + dst * (1 - src.a) == dst bit-for-bit
        float dstR = 0.73f, dstG = 0.41f, dstB = 0.19f, dstA = 1.0f;
        assertEquals(dstR, empty.r() + dstR * (1.0f - empty.a()), 0.0f);
        assertEquals(dstG, empty.g() + dstG * (1.0f - empty.a()), 0.0f);
        assertEquals(dstB, empty.b() + dstB * (1.0f - empty.a()), 0.0f);
        assertEquals(dstA, empty.a() + dstA * (1.0f - empty.a()), 0.0f);

        // 2. Typical translucent water + glass pixel -> matches vanilla Haar reconstruction
        float c0x = 0.45f, c0y = 0.12f, c0z = -0.05f, c0w = 0.08f;
        float c1x = 0.02f, c1y = -0.03f, c1z = 0.04f, c1w = 0.05f;
        float accumR = 0.25f, accumG = 0.50f, accumB = 0.75f, accumA = 0.60f;
        TileLocalOitShaderSource.CompositePixel water = TileLocalOitShaderSource.evaluateRank2Composite(
                accumR, accumG, accumB, accumA, c0x, c0y, c0z, c0w, c1x, c1y, c1z, c1w);
        assertFalse(water.earlyOutNoOp());
        float expectedAbs = c0x + c0y + 1.41421356237f * c0w + 2.0f * c1w;
        float expectedTrans = Math.max(0.0001f, Math.min(1.0f, (float) Math.exp(-expectedAbs)));
        float expectedCov = 1.0f - expectedTrans;
        float expectedNorm = expectedCov / accumA;
        assertEquals(accumR * expectedNorm, water.r(), 1e-6f);
        assertEquals(accumG * expectedNorm, water.g(), 1e-6f);
        assertEquals(accumB * expectedNorm, water.b(), 1e-6f);
        assertEquals(expectedCov, water.a(), 1e-6f);

        // 3. Fully opaque stack (transmittance < 0.02) -> coverage snaps to 1.0
        TileLocalOitShaderSource.CompositePixel opaque = TileLocalOitShaderSource.evaluateRank2Composite(
                0.30f, 0.40f, 0.50f, 0.90f, 4.5f, 0.5f, 0f, 0f, 0f, 0f, 0f, 0f);
        assertFalse(opaque.earlyOutNoOp());
        assertEquals(1.0f, opaque.a(), 1e-6f);
        assertEquals(0.30f / 0.90f, opaque.r(), 1e-6f);
        assertEquals(0.40f / 0.90f, opaque.g(), 1e-6f);
        assertEquals(0.50f / 0.90f, opaque.b(), 1e-6f);

        // 4. Additive-only glowing particle (c0.x == 0, accum.a == 0, accum.rgb > 0) -> NOT early-out!
        TileLocalOitShaderSource.CompositePixel additive = TileLocalOitShaderSource.evaluateRank2Composite(
                0.65f, 0.20f, 0.05f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f);
        assertFalse(additive.earlyOutNoOp());
        assertEquals(0.65f, additive.r(), 1e-6f);
        assertEquals(0.20f, additive.g(), 1e-6f);
        assertEquals(0.05f, additive.b(), 1e-6f);
        assertEquals(0.0f, additive.a(), 1e-6f);
    }

    private static void assertValidSpirvHeader(byte[] spv) {
        assertNotNull(spv);
        assertTrue(spv.length >= 20 && (spv.length % 4) == 0, "Invalid SPIR-V length: " + spv.length);
        int magic = ByteBuffer.wrap(spv, 0, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
        assertEquals(0x07230203, magic, "Expected SPIR-V magic 0x07230203");
    }

    private static boolean isToolAvailable(String toolName) {
        try {
            Process p = new ProcessBuilder("which", toolName).redirectErrorStream(true).start();
            return p.waitFor() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static String runToolOrFail(String... command) throws Exception {
        Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = p.waitFor();
        assertEquals(0, code, "Command failed (" + String.join(" ", command) + "):\n" + output);
        return output;
    }
}
