package org.aurora.borealium.vk2;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.OptionalDouble;

import static org.junit.jupiter.api.Assertions.*;

class HoneykrispAndGuiElisionTest {
    @BeforeEach
    void setUp() {
        VulkanFastPathConfig.resetDefaults();
        VulkanFastPathConfig.resetStats();
        VulkanFastPathConfig.statsEnabled = true;
        GuiDepthElisionHelper.endGuiPhase();
        GuiDepthElisionHelper.resetBlurGateForTesting();
        HoneykrispGpuDetector.recordActiveDeviceVendorId(0);
    }

    @AfterEach
    void tearDown() {
        VulkanFastPathConfig.statsEnabled = false;
        VulkanFastPathConfig.resetDefaults();
        VulkanFastPathConfig.resetStats();
        GuiDepthElisionHelper.endGuiPhase();
        GuiDepthElisionHelper.resetBlurGateForTesting();
        HoneykrispGpuDetector.recordActiveDeviceVendorId(0);
    }

    @Test
    void selectsVkIndirectOnlyOnHoneykrispOrAppleSiliconWithMultiDrawIndirect() {
        // Apple vendor ID 0x106B (M4 Max J616C)
        assertTrue(HoneykrispGpuDetector.shouldPreferVkIndirect(
                true, true, 0x106B, "Apple M4 Max (G16S)", "Apple", "Mesa 26.1"));
        // Honeykrisp name match even if vendorId unavailable (0)
        assertTrue(HoneykrispGpuDetector.shouldPreferVkIndirect(
                true, true, 0, "Apple M4 Max", "Mesa", "Honeykrisp 26.1.0"));
        assertTrue(HoneykrispGpuDetector.shouldPreferVkIndirect(
                true, true, 0, "Apple M3 Pro", "", ""));

        // Negative cases: NVIDIA, AMD, Intel, substring trap ("Pineapple"), missing feature, OpenGL, disabled
        assertFalse(HoneykrispGpuDetector.shouldPreferVkIndirect(
                true, true, 0x10DE, "NVIDIA GeForce RTX 4090", "NVIDIA", "570.0"));
        assertFalse(HoneykrispGpuDetector.shouldPreferVkIndirect(
                true, true, 0x1002, "AMD Radeon RX 7900 XTX", "AMD", "RADV"));
        assertFalse(HoneykrispGpuDetector.shouldPreferVkIndirect(
                true, true, 0x8086, "Intel Arc B580", "Intel", "ANV"));
        assertFalse(HoneykrispGpuDetector.shouldPreferVkIndirect(
                true, true, 0, "Pineapple Virtual GPU", "Snapple Corp", "driver"));
        assertFalse(HoneykrispGpuDetector.shouldPreferVkIndirect(
                true, false, 0x106B, "Apple M4 Max", "Apple", "Honeykrisp"));
        assertFalse(HoneykrispGpuDetector.shouldPreferVkIndirect(
                false, true, 0x106B, "Apple M4 Max", "Apple", "Honeykrisp"));

        VulkanFastPathConfig.honeykrispIndirectBackend = false;
        assertFalse(HoneykrispGpuDetector.shouldPreferVkIndirect(
                true, true, 0x106B, "Apple M4 Max", "Apple", "Honeykrisp"));
    }

    @Test
    void narrowsPushConstantStagesWithoutComputeOrRayTracingBits() {
        int standard = HoneykrispGpuDetector.computePushConstantStageMask(false);
        assertEquals(0x11, standard);
        assertEquals(0, standard & HoneykrispGpuDetector.VK_SHADER_STAGE_COMPUTE_BIT);
        assertEquals(0, standard & HoneykrispGpuDetector.VK_SHADER_STAGE_TASK_BIT_EXT);
        assertEquals(0, standard & HoneykrispGpuDetector.VK_SHADER_STAGE_MESH_BIT_EXT);

        int withMesh = HoneykrispGpuDetector.computePushConstantStageMask(true);
        assertEquals(0xD1, withMesh);
        assertEquals(0, withMesh & HoneykrispGpuDetector.VK_SHADER_STAGE_COMPUTE_BIT);
        assertNotEquals(0, withMesh & HoneykrispGpuDetector.VK_SHADER_STAGE_TASK_BIT_EXT);
        assertNotEquals(0, withMesh & HoneykrispGpuDetector.VK_SHADER_STAGE_MESH_BIT_EXT);

        assertTrue(HoneykrispGpuDetector.hasMeshShaderExtension(List.of("Device: VK_EXT_mesh_shader")));
        assertTrue(HoneykrispGpuDetector.hasMeshShaderExtension(List.of("VK_EXT_mesh_shader")));
        assertFalse(HoneykrispGpuDetector.hasMeshShaderExtension(List.of("Device: VK_KHR_dynamic_rendering")));

        VulkanFastPathConfig.narrowPushConstantStages = false;
        assertEquals(HoneykrispGpuDetector.VK_SHADER_STAGE_ALL,
                HoneykrispGpuDetector.computePushConstantStageMask(false));
    }

    @Test
    void elidesGuiDepthWhenNoPipelineWantsDepthAndLazilyClearsWhenModdedPipelineDoes() {
        // Pure 2D vanilla GUI draws
        assertTrue(GuiDepthElisionHelper.canElideDepthAttachment(new boolean[]{false, false, false}));
        assertTrue(GuiDepthElisionHelper.canElideDepthAttachment(new boolean[]{}));

        // Modded GUI pipeline with non-null depthStencilState
        assertFalse(GuiDepthElisionHelper.canElideDepthAttachment(new boolean[]{false, true, false}));

        // Deferred pre-GUI clear + lazy Reversed-Z 0.0 consumption
        Object mainDepth = new Object();
        Object otherDepth = new Object();
        GuiDepthElisionHelper.markPreGuiDepthClearDeferred(mainDepth, 0.0);
        assertTrue(GuiDepthElisionHelper.hasDeferredPreGuiDepthClear());
        assertEquals(1L, VulkanFastPathConfig.STAT_GUI_DEPTH_CLEARS_ELIDED.get());

        // Non-matching depth texture must not consume mainDepth's deferred clear
        assertTrue(GuiDepthElisionHelper.consumeDeferredPreGuiDepthClear(otherDepth).isEmpty());
        assertTrue(GuiDepthElisionHelper.hasDeferredPreGuiDepthClear());

        // Matching modded GUI pass consumes exact Reversed-Z 0.0 clear once
        OptionalDouble consumed = GuiDepthElisionHelper.consumeDeferredPreGuiDepthClear(mainDepth);
        assertTrue(consumed.isPresent());
        assertEquals(0L, Double.doubleToRawLongBits(consumed.getAsDouble()));
        assertFalse(GuiDepthElisionHelper.hasDeferredPreGuiDepthClear());
        assertTrue(GuiDepthElisionHelper.consumeDeferredPreGuiDepthClear(mainDepth).isEmpty());

        // endGuiPhase cleans up unconsumed clear
        GuiDepthElisionHelper.markPreGuiDepthClearDeferred(mainDepth, 0.0);
        GuiDepthElisionHelper.endGuiPhase();
        assertFalse(GuiDepthElisionHelper.hasDeferredPreGuiDepthClear());
    }

    @Test
    void dynamicBlurGateAllowsGameplayAndRespectsOpenScreenAndCloseGrace() {
        DirectSwapchainPolicy.ScreenBlurGate gate = new DirectSwapchainPolicy.ScreenBlurGate();
        long grace = DirectSwapchainPolicy.ScreenBlurGate.CLOSE_GRACE_NANOS;
        long t0 = 10_000_000_000L;

        // Active gameplay with blur/polyblur installed and no open screen -> elision ACTIVE!
        assertTrue(GuiDepthElisionHelper.canElideGuiDepthWithGate(gate, true, true, false, false, t0));
        // Repeated checks within the same frame stay idempotent and active
        assertTrue(GuiDepthElisionHelper.canElideGuiDepthWithGate(gate, true, true, false, false, t0 + 1_000L));

        // Opening a screen/menu/inventory/chat -> elision BLOCKED while screen is open
        long openTime = t0 + 16_000_000L;
        assertFalse(GuiDepthElisionHelper.canElideGuiDepthWithGate(gate, true, true, true, false, openTime));

        // Closing the screen -> stays BLOCKED throughout blur fade-out close-grace window
        long closeTime = openTime + 500_000_000L;
        assertFalse(GuiDepthElisionHelper.canElideGuiDepthWithGate(gate, true, true, false, false, closeTime));
        assertFalse(GuiDepthElisionHelper.canElideGuiDepthWithGate(
                gate, true, true, false, false, openTime + grace - 1L));

        // Once close-grace expires -> gameplay elision resumes automatically
        assertTrue(GuiDepthElisionHelper.canElideGuiDepthWithGate(
                gate, true, true, false, false, openTime + grace));

        // Without blur mod -> open screens do not block depth elision
        assertTrue(GuiDepthElisionHelper.canElideGuiDepthWithGate(gate, true, false, true, false, openTime + grace));

        // Disabled or panorama active -> always blocked
        assertFalse(GuiDepthElisionHelper.canElideGuiDepthWithGate(gate, false, false, false, false, openTime + grace));
        assertFalse(GuiDepthElisionHelper.canElideGuiDepthWithGate(gate, true, false, false, true, openTime + grace));

        // Shared static gate behaves identically across frames and is NOT cleared by endGuiPhase()
        assertTrue(GuiDepthElisionHelper.canElideGuiDepth(true, true, false, false, t0));
        assertFalse(GuiDepthElisionHelper.canElideGuiDepth(true, true, true, false, openTime));
        GuiDepthElisionHelper.endGuiPhase();
        assertTrue(GuiDepthElisionHelper.isBlurModBlocking(true, false, openTime + grace - 1L));
        assertFalse(GuiDepthElisionHelper.isBlurModBlocking(true, false, openTime + grace));
    }

    @Test
    void alignsRgba8TextureUploadsToVec4WithoutSkewingPixels() {
        assertEquals(16L, TextureUploadAligner.computeStagingAlignment());

        // Width alignment rules
        assertEquals(3, TextureUploadAligner.computeAlignedRowLength(true, 3));
        assertEquals(4, TextureUploadAligner.computeAlignedRowLength(true, 4));
        assertEquals(8, TextureUploadAligner.computeAlignedRowLength(true, 5));
        assertEquals(8, TextureUploadAligner.computeAlignedRowLength(true, 7));
        assertEquals(8, TextureUploadAligner.computeAlignedRowLength(true, 8));
        assertEquals(16, TextureUploadAligner.computeAlignedRowLength(true, 13));
        assertEquals(16, TextureUploadAligner.computeAlignedRowLength(true, 16));
        // Non-RGBA8 format never padded
        assertEquals(5, TextureUploadAligner.computeAlignedRowLength(false, 5));

        // Zero-copy when already aligned
        ByteBuffer alignedSrc = ByteBuffer.allocate(8 * 2 * 4);
        assertSame(alignedSrc, TextureUploadAligner.prepareUploadBuffer(alignedSrc, 8, 2, 8));

        // Pixel-exact repack for 5x3 RGBA8 texture -> alignedRowLength = 8
        int width = 5;
        int height = 3;
        int alignedRow = TextureUploadAligner.computeAlignedRowLength(true, width);
        assertEquals(8, alignedRow);

        ByteBuffer src = ByteBuffer.allocate(width * height * 4);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                src.put((byte) (y * 10 + x));
                src.put((byte) (100 + x));
                src.put((byte) (200 + y));
                src.put((byte) 0xFF);
            }
        }
        src.flip();
        int origPos = src.position();

        ByteBuffer repacked = TextureUploadAligner.prepareUploadBuffer(src, width, height, alignedRow);
        assertNotSame(src, repacked);
        assertEquals(origPos, src.position(), "Original ByteBuffer position must be preserved");
        assertEquals(alignedRow * height * 4, repacked.remaining());
        assertEquals(1L, VulkanFastPathConfig.STAT_VEC4_TEXTURE_UPLOADS_ALIGNED.get());

        // Verify every pixel and zero padding
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < alignedRow; x++) {
                int off = (y * alignedRow + x) * 4;
                if (x < width) {
                    assertEquals((byte) (y * 10 + x), repacked.get(off));
                    assertEquals((byte) (100 + x), repacked.get(off + 1));
                    assertEquals((byte) (200 + y), repacked.get(off + 2));
                    assertEquals((byte) 0xFF, repacked.get(off + 3));
                } else {
                    assertEquals(0, repacked.get(off));
                    assertEquals(0, repacked.get(off + 1));
                    assertEquals(0, repacked.get(off + 2));
                    assertEquals(0, repacked.get(off + 3));
                }
            }
        }

        // Consecutive repacks reuse the thread-local direct scratch buffer without reallocating
        ByteBuffer repacked2 = TextureUploadAligner.prepareUploadBuffer(src, width, height, alignedRow);
        assertTrue(repacked2.isDirect());
        assertEquals(alignedRow * height * 4, repacked2.remaining());

        // Unexpectedly short buffer falls back safely without throwing
        ByteBuffer shortBuf = ByteBuffer.allocate(10);
        assertSame(shortBuf, TextureUploadAligner.prepareUploadBuffer(shortBuf, 5, 3, 8));
    }
}
