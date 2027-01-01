package org.aurora.borealium.vk2;

import org.aurora.borealium.ffm.NativeFfmBridge;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit and native-FFM integration tests for Wave 8B fast {@code UNIFORM_TEXEL_BUFFER}
 * push descriptors ({@code -Dborealium.fastPushTexelBuffers} + {@link CommandBufferStateCache}
 * + {@link NativeCommandStreamEncoder#OP_PUSH_DESCRIPTOR_SET}).
 */
final class FastPushTexelBufferTest {

    @BeforeEach
    void setUp() {
        VulkanFastPathConfig.resetDefaults();
        VulkanFastPathConfig.resetStats();
        VulkanFastPathConfig.statsEnabled = true;
        TexelBufferViewCache.setSgvulkaniteLoadedForTest(false);
    }

    @AfterEach
    void tearDown() {
        TexelBufferViewCache.setSgvulkaniteLoadedForTest(false);
        VulkanFastPathConfig.statsEnabled = false;
        VulkanFastPathConfig.resetDefaults();
        VulkanFastPathConfig.resetStats();
    }

    @Test
    void fastPushTexelBuffersFlagDefaultsTrueAndRespectsFallbackGates() {
        assertTrue(VulkanFastPathConfig.parseDefaultTrue(null));
        assertTrue(VulkanFastPathConfig.parseDefaultTrue(""));
        assertTrue(VulkanFastPathConfig.parseDefaultTrue("true"));
        assertTrue(VulkanFastPathConfig.parseDefaultTrue(" TRUE "));
        assertFalse(VulkanFastPathConfig.parseDefaultTrue("false"));
        assertFalse(VulkanFastPathConfig.parseDefaultTrue(" FALSE "));

        assertTrue(VulkanFastPathConfig.isFastPushTexelBuffersEnabled());

        // -Dborealium.fastPushTexelBuffers=false disables fast texel push cleanly
        VulkanFastPathConfig.fastPushTexelBuffers = false;
        assertFalse(VulkanFastPathConfig.isFastPushTexelBuffersEnabled());
        VulkanFastPathConfig.fastPushTexelBuffers = true;
        assertTrue(VulkanFastPathConfig.isFastPushTexelBuffersEnabled());

        // sgvulkanite owning the texel view cache disables fast texel push cleanly
        TexelBufferViewCache.setSgvulkaniteLoadedForTest(true);
        assertFalse(VulkanFastPathConfig.isFastPushTexelBuffersEnabled());
        TexelBufferViewCache.setSgvulkaniteLoadedForTest(false);
        assertTrue(VulkanFastPathConfig.isFastPushTexelBuffersEnabled());

        // Disabling TexelBufferViewCache disables fast texel push cleanly
        VulkanFastPathConfig.texelBufferViewCache = false;
        assertFalse(VulkanFastPathConfig.isFastPushTexelBuffersEnabled());
        VulkanFastPathConfig.texelBufferViewCache = true;
        assertTrue(VulkanFastPathConfig.isFastPushTexelBuffersEnabled());

        // Global vk2 disable turns off fast texel push
        VulkanFastPathConfig.disableAll();
        assertFalse(VulkanFastPathConfig.isFastPushTexelBuffersEnabled());
        VulkanFastPathConfig.resetDefaults();
        assertTrue(VulkanFastPathConfig.isFastPushTexelBuffersEnabled());
    }

    @Test
    void resolveTexelBufferViewReturnsZeroForNullOrDisabledInputs() {
        assertEquals(0L, FastPushDescriptorWriter.resolveTexelBufferView(null, null, null, null, null));

        VulkanFastPathConfig.fastPushTexelBuffers = false;
        assertEquals(0L, FastPushDescriptorWriter.resolveTexelBufferView(null, null, null, null, null));
    }

    @Test
    void terrainPassesWithSectionTimeInfoTexelBufferBatchThroughFastPushAndElideUnchanged() throws Throwable {
        assertTrue(NativeFfmBridge.isVkCmdStreamAvailable(), "Native command stream must be loaded");

        final long cb = 0x40008000L;
        final long terrainLayout = 0xABCD1000L;
        final long chunkUbo = 0x10001L;
        final long blockSampler = 0x20001L;
        final long blockImgView = 0x20002L;
        final long lightSampler = 0x30001L;
        final long lightImgView = 0x30002L;
        final long sectionTimeViewA = 0x7E010001L;
        final long sectionTimeViewB = 0x7E010002L;

        CommandBufferStateCache stateCache = new CommandBufferStateCache();

        try (NativeCommandStreamAndPresentTest.MockVkRecorder rec =
                     new NativeCommandStreamAndPresentTest.MockVkRecorder();
             NativeCommandStreamEncoder stream = rec.createEncoder(8192)) {

            // Pass 1 (SOLID): UBO + 2 samplers + u_SectionTimeInfo (TEXEL_BUFFER) all dirty -> 4 writes
            emitTerrainPush(
                    stream, stateCache, cb, terrainLayout,
                    chunkUbo, 0L, 256L,
                    blockSampler, blockImgView,
                    lightSampler, lightImgView,
                    sectionTimeViewA);
            assertEquals(1, stream.pendingCommandCount());

            // Pass 2 (CUTOUT): identical bindings -> 0 writes (fully elided, 0 commands appended)
            emitTerrainPush(
                    stream, stateCache, cb, terrainLayout,
                    chunkUbo, 0L, 256L,
                    blockSampler, blockImgView,
                    lightSampler, lightImgView,
                    sectionTimeViewA);
            assertEquals(1, stream.pendingCommandCount());

            // Pass 3 (TRANSLUCENT): only u_SectionTimeInfo view handle changed -> 1 texel write only
            emitTerrainPush(
                    stream, stateCache, cb, terrainLayout,
                    chunkUbo, 0L, 256L,
                    blockSampler, blockImgView,
                    lightSampler, lightImgView,
                    sectionTimeViewB);
            assertEquals(2, stream.pendingCommandCount());

            // All 3 terrain passes flush in ONE native FFM call
            assertEquals(2, stream.flush());
            assertEquals(1L, VulkanFastPathConfig.STAT_CMD_STREAM_FLUSHES.get());
            assertEquals(List.of(
                    "PUSH_DS:cb=40008000,bp=0,layout=abcd1000,set=0,writes=["
                            + "b0:t6:buf=10001@0+256;"
                            + "b1:t1:img=20001/20002:1;"
                            + "b2:t1:img=30001/30002:1;"
                            + "b3:t4:texel=7e010001]",
                    "PUSH_DS:cb=40008000,bp=0,layout=abcd1000,set=0,writes=["
                            + "b3:t4:texel=7e010002]"
            ), rec.log);
        }
    }

    private static void emitTerrainPush(
            NativeCommandStreamEncoder stream,
            CommandBufferStateCache stateCache,
            long cb,
            long layout,
            long uboBuf,
            long uboOff,
            long uboRange,
            long s1,
            long iv1,
            long s2,
            long iv2,
            long texelView) {
        stateCache.prepareDescriptorDiff(cb, layout);
        boolean d0 = stateCache.isUniformBufferChanged(0, uboBuf, uboOff, uboRange);
        boolean d1 = stateCache.isSamplerChanged(1, s1, iv1, VK10.VK_IMAGE_LAYOUT_GENERAL);
        boolean d2 = stateCache.isSamplerChanged(2, s2, iv2, VK10.VK_IMAGE_LAYOUT_GENERAL);
        boolean d3 = stateCache.isTexelBufferChanged(3, texelView);
        int dirtyCount = (d0 ? 1 : 0) + (d1 ? 1 : 0) + (d2 ? 1 : 0) + (d3 ? 1 : 0);
        if (dirtyCount == 0) {
            return;
        }
        int pktOff = stream.beginPushDescriptorSetRaw(
                null, cb, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, layout, 0, dirtyCount);
        assertTrue(pktOff >= 0);
        int w = 0;
        if (d0) {
            stream.writePushDescriptorBuffer(
                    pktOff, w++, 0, VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, uboBuf, uboOff, uboRange);
            stateCache.recordUniformBuffer(0, uboBuf, uboOff, uboRange);
        }
        if (d1) {
            stream.writePushDescriptorImage(
                    pktOff, w++, 1, VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                    s1, iv1, VK10.VK_IMAGE_LAYOUT_GENERAL);
            stateCache.recordSampler(1, s1, iv1, VK10.VK_IMAGE_LAYOUT_GENERAL);
        }
        if (d2) {
            stream.writePushDescriptorImage(
                    pktOff, w++, 2, VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                    s2, iv2, VK10.VK_IMAGE_LAYOUT_GENERAL);
            stateCache.recordSampler(2, s2, iv2, VK10.VK_IMAGE_LAYOUT_GENERAL);
        }
        if (d3) {
            stream.writePushDescriptorTexelBuffer(
                    pktOff, w++, 3, VK10.VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER, texelView);
            stateCache.recordTexelBuffer(3, texelView);
        }
        assertEquals(dirtyCount, w);
        stream.commitPushDescriptorSet(pktOff, dirtyCount);
    }
}
