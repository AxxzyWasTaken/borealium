package org.aurora.borealium.vk2;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.aurora.borealium.vk2.ScopedBarrierTracker.*;
import static org.junit.jupiter.api.Assertions.*;

class ScopedBarrierTrackerTest {
    @BeforeEach
    void setUp() {
        VulkanFastPathConfig.resetDefaults();
        VulkanFastPathConfig.resetStats();
        VulkanFastPathConfig.statsEnabled = true;
    }

    @AfterEach
    void tearDown() {
        VulkanFastPathConfig.statsEnabled = false;
        VulkanFastPathConfig.resetDefaults();
        VulkanFastPathConfig.resetStats();
    }

    @Test
    void batchesDisjointCopiesWithZeroInterCopyBarriersForHkCopyPending() {
        ScopedBarrierTracker tracker = new ScopedBarrierTracker();

        // 32 disjoint buffer uploads into distinct offsets of the same vertex arena (exact Sodium pattern)
        for (int i = 0; i < 32; i++) {
            long srcOff = i * 4096L;
            long dstOff = i * 4096L;
            BarrierSpec pre = tracker.beforeBufferTransfer(
                    100L, srcOff, 200L, dstOff, 4096L, USAGE_VERTEX, false);
            assertTrue(pre.isEmpty(), "Disjoint copy " + i + " must not emit an inter-copy barrier");
            tracker.afterBufferTransfer(100L, srcOff, 200L, dstOff, 4096L, USAGE_VERTEX);
        }

        assertEquals(32, tracker.batchCopyCount());
        assertTrue(tracker.hasPendingBufferTransfer());
        assertEquals(32L, VulkanFastPathConfig.STAT_GLOBAL_BARRIERS_ELIMINATED.get());

        // Single deferred COPY -> VERTEX_ATTRIBUTE_INPUT barrier before render pass
        BarrierSpec passPre = tracker.beforeRenderPass(new long[]{1L}, 1, 2L, false);
        assertEquals(STAGE_COPY, passPre.srcStageMask());
        assertEquals(ACCESS_TRANSFER_WRITE, passPre.srcAccessMask());
        assertEquals(STAGE_VERTEX_ATTRIBUTE_INPUT, passPre.dstStageMask());
        assertEquals(ACCESS_VERTEX_ATTRIBUTE_READ, passPre.dstAccessMask());
        assertEquals(DEP_NONE, passPre.dependencyFlags());
        assertFalse(tracker.hasPendingBufferTransfer());
    }

    @Test
    void emitsNarrowCopyToCopyBarrierOnRawWawWarOverlapsAndDefragChains() {
        ScopedBarrierTracker tracker = new ScopedBarrierTracker();

        // Copy 1: staging(100)[0..256) -> arena(200)[0..256)
        assertTrue(tracker.beforeBufferTransfer(100L, 0, 200L, 0, 256, USAGE_VERTEX, false).isEmpty());
        tracker.afterBufferTransfer(100L, 0, 200L, 0, 256, USAGE_VERTEX);

        // Adjacent non-overlapping [256..512) must NOT trigger overlap
        assertTrue(tracker.beforeBufferTransfer(100L, 256, 200L, 256, 256, USAGE_VERTEX, false).isEmpty());
        tracker.afterBufferTransfer(100L, 256, 200L, 256, 256, USAGE_VERTEX);

        // RAW overlap (defrag chain): arena(200)[128..384) -> arena(200)[1024..1280)
        BarrierSpec raw = tracker.beforeBufferTransfer(200L, 128, 200L, 1024, 256, USAGE_VERTEX, false);
        assertFalse(raw.isEmpty());
        assertEquals(STAGE_COPY, raw.srcStageMask());
        assertEquals(ACCESS_TRANSFER_WRITE, raw.srcAccessMask());
        assertEquals(STAGE_COPY, raw.dstStageMask());
        assertEquals(ACCESS_TRANSFER_READ | ACCESS_TRANSFER_WRITE, raw.dstAccessMask());
        tracker.afterBufferTransfer(200L, 128, 200L, 1024, 256, USAGE_VERTEX);

        // WAW overlap: overwriting arena(200)[1100..1200)
        BarrierSpec waw = tracker.beforeBufferTransfer(100L, 0, 200L, 1100, 100, USAGE_VERTEX, false);
        assertEquals(STAGE_COPY, waw.srcStageMask());
        assertEquals(STAGE_COPY, waw.dstStageMask());
        tracker.afterBufferTransfer(100L, 0, 200L, 1100, 100, USAGE_VERTEX);

        // WAR overlap: writing into staging(100)[50..150) which was just read by WAW copy
        BarrierSpec war = tracker.beforeBufferTransfer(300L, 0, 100L, 50, 100, USAGE_COPY_SRC, false);
        assertEquals(STAGE_COPY, war.srcStageMask());
        assertEquals(STAGE_COPY, war.dstStageMask());
    }

    @Test
    void emitsExecutionOnlyWarBarrierBeforeOverwritingBufferReadByRenderPass() {
        ScopedBarrierTracker tracker = new ScopedBarrierTracker();
        tracker.recordBufferRead(777L);

        // Writing a DIFFERENT buffer (888) needs no WAR barrier
        assertTrue(tracker.beforeBufferTransfer(100L, 0, 888L, 0, 64, USAGE_UNIFORM, true).isEmpty());

        // Overwriting buffer 777 in same CB needs execution-only WAR barrier (including MESH_SHADER_EXT)
        BarrierSpec war = tracker.beforeBufferTransfer(100L, 0, 777L, 0, 64, USAGE_UNIFORM, true);
        assertFalse(war.isEmpty());
        assertEquals(0L, war.srcAccessMask());
        assertEquals(0L, war.dstAccessMask());
        assertTrue((war.srcStageMask() & STAGE_VERTEX_SHADER) != 0);
        assertTrue((war.srcStageMask() & STAGE_FRAGMENT_SHADER) != 0);
        assertTrue((war.srcStageMask() & STAGE_MESH_SHADER_EXT) != 0);
        assertEquals(STAGE_COPY, war.dstStageMask());
    }

    @Test
    void mapsSgvulkanite0x300StorageUsageToShaderStorageReadAndMeshStage() {
        long[] texelNoMesh = mapBufferUsageToConsumer(USAGE_UNIFORM_TEXEL_BUFFER, false);
        assertTrue((texelNoMesh[1] & ACCESS_SHADER_SAMPLED_READ) != 0);
        assertTrue((texelNoMesh[1] & ACCESS_SHADER_STORAGE_READ) != 0,
                "0x300 usage must include SHADER_STORAGE_READ for sgvulkanite SSBOs");
        assertTrue((texelNoMesh[0] & STAGE_COMPUTE_SHADER) != 0);
        assertEquals(0L, texelNoMesh[0] & STAGE_MESH_SHADER_EXT);

        long[] indirectWithMesh = mapBufferUsageToConsumer(USAGE_INDIRECT_PARAMETERS, true);
        assertTrue((indirectWithMesh[0] & STAGE_DRAW_INDIRECT) != 0);
        assertTrue((indirectWithMesh[0] & STAGE_MESH_SHADER_EXT) != 0);
        assertTrue((indirectWithMesh[1] & ACCESS_INDIRECT_COMMAND_READ) != 0);
        assertTrue((indirectWithMesh[1] & ACCESS_SHADER_STORAGE_READ) != 0);

        // Conservative fallback for unknown/0 usage
        long[] unknown = mapBufferUsageToConsumer(0, true);
        assertTrue((unknown[1] & ACCESS_SHADER_STORAGE_READ) != 0);
        assertTrue((unknown[0] & STAGE_MESH_SHADER_EXT) != 0);
    }

    @Test
    void emitsLocalByRegionMergeBarrierForSameTargetPassesAndSampledBarrierForTargetSwitch() {
        ScopedBarrierTracker tracker = new ScopedBarrierTracker();

        // Pass 1 writes color=10, depth=20
        assertTrue(tracker.beforeRenderPass(new long[]{10L}, 1, 20L, false).isEmpty());
        tracker.afterRenderPass(new long[]{10L}, 1, 20L);

        // Pass 2 renders to the EXACT same color=10, depth=20 -> HK_M5_MERGE_DEP_LOCAL (BY_REGION_BIT)!
        BarrierSpec local = tracker.beforeRenderPass(new long[]{10L}, 1, 20L, false);
        assertEquals(LOCAL_ATTACHMENT_MERGE_BARRIER, local);
        assertEquals(DEP_BY_REGION_BIT, local.dependencyFlags());
        assertEquals(1L, VulkanFastPathConfig.STAT_LOCAL_MERGE_BARRIERS.get());

        tracker.afterRenderPass(new long[]{10L}, 1, 20L);

        // Pass 3 switches to post-process target color=30 (no depth) -> must make 10 & 20 visible to shaders!
        BarrierSpec cross = tracker.beforeRenderPass(new long[]{30L}, 1, 0L, false);
        assertEquals(DEP_NONE, cross.dependencyFlags());
        assertEquals(ATTACHMENT_STAGES, cross.srcStageMask());
        assertTrue((cross.dstStageMask() & STAGE_FRAGMENT_SHADER) != 0);
        assertTrue((cross.dstAccessMask() & ACCESS_SHADER_SAMPLED_READ) != 0);
        assertFalse(tracker.hasDirtyAttachments());
    }

    @Test
    void handlesHiZComputeFlushSwapchainBlitReadbackAndStandaloneClear() {
        ScopedBarrierTracker tracker = new ScopedBarrierTracker();
        tracker.afterRenderPass(new long[]{10L}, 1, 20L);

        // Standalone clear WAW against dirty attachment 20
        BarrierSpec preClear = tracker.beforeStandaloneClear(20L, false);
        assertEquals(ATTACHMENT_STAGES, preClear.srcStageMask());
        assertEquals(STAGE_CLEAR, preClear.dstStageMask());
        tracker.afterStandaloneClear();

        // Compute flush (T6 Hi-Z) flushes both dirty attachments and clear writes to COMPUTE_SHADER
        BarrierSpec hiz = tracker.beforeCompute(false);
        assertTrue((hiz.srcStageMask() & ATTACHMENT_STAGES) != 0);
        assertTrue((hiz.srcStageMask() & STAGE_CLEAR) != 0);
        assertEquals(STAGE_COMPUTE_SHADER, hiz.dstStageMask());
        assertTrue((hiz.dstAccessMask() & ACCESS_SHADER_SAMPLED_READ) != 0);
        assertTrue(tracker.beforeCompute(false).isEmpty());

        // Swapchain blit flush: must sync BOTH dirty attachments AND the earlier standalone clear
        // (because beforeCompute synced STAGE_CLEAR only for CONSUMER_COMPUTE, not CONSUMER_BLIT)
        tracker.afterRenderPass(new long[]{10L}, 1, 0L);
        BarrierSpec blit = tracker.beforeSwapchainBlit();
        assertEquals(ATTACHMENT_STAGES | STAGE_CLEAR, blit.srcStageMask());
        assertEquals(STAGE_BLIT, blit.dstStageMask());
        assertEquals(ACCESS_TRANSFER_READ, blit.dstAccessMask());

        // Screenshot readback (F2)
        tracker.afterRenderPass(new long[]{10L}, 1, 0L);
        BarrierSpec preReadback = tracker.beforeTextureToBufferReadback(10L);
        assertEquals(STAGE_COPY, preReadback.dstStageMask());
        assertEquals(ACCESS_TRANSFER_READ, preReadback.dstAccessMask());

        BarrierSpec postReadback = tracker.afterTextureToBufferReadback();
        assertEquals(STAGE_COPY, postReadback.srcStageMask());
        assertEquals(STAGE_HOST | STAGE_COPY, postReadback.dstStageMask());
        assertEquals(ACCESS_HOST_READ | ACCESS_TRANSFER_READ, postReadback.dstAccessMask());
    }

    @Test
    void adversarialContrastingWorkloadStressBatchOverflowAndRapidOscillation() {
        ScopedBarrierTracker tracker = new ScopedBarrierTracker();

        // 1. Copy batch > 64 disjoint copies: must flush wave at cap without failing or emitting ALL_COMMANDS
        int waveBarriers = 0;
        for (int i = 0; i < 200; i++) {
            BarrierSpec b = tracker.beforeBufferTransfer(
                    1000L, i * 64L, 2000L, i * 64L, 64L, USAGE_VERTEX, false);
            if (!b.isEmpty()) {
                assertEquals(STAGE_COPY, b.srcStageMask());
                assertEquals(STAGE_COPY, b.dstStageMask());
                assertEquals(0L, b.srcStageMask() & STAGE_ALL_COMMANDS);
                waveBarriers++;
            }
            tracker.afterBufferTransfer(1000L, i * 64L, 2000L, i * 64L, 64L, USAGE_VERTEX);
        }
        assertEquals(3, waveBarriers, "200 copies with cap=64 should emit exactly 3 wave-boundary barriers");

        // 2. Read-buffer table overflow (>64 unique buffers): must conservatively emit WAR on unseen buffer
        for (int i = 1; i <= 70; i++) {
            tracker.recordBufferRead(5000L + i);
        }
        BarrierSpec overflowWar = tracker.beforeBufferTransfer(
                1000L, 0, 99999L, 0, 64L, USAGE_UNIFORM, false);
        assertFalse(overflowWar.isEmpty(), "Overflowed read-buffer set must conservatively trigger WAR");
        assertTrue((overflowWar.dstStageMask() & STAGE_COPY) != 0);

        // 3. Rapid alternating copy -> draw -> copy -> draw oscillation (1000 cycles)
        tracker.reset();
        for (int iter = 0; iter < 1000; iter++) {
            long buf = 10_000L + (iter & 7);
            BarrierSpec preCopy = tracker.beforeBufferTransfer(1L, 0, buf, 0, 128, USAGE_UNIFORM, false);
            assertEquals(0L, preCopy.srcStageMask() & STAGE_ALL_COMMANDS);
            tracker.afterBufferTransfer(1L, 0, buf, 0, 128, USAGE_UNIFORM);

            BarrierSpec prePass = tracker.beforeRenderPass(new long[]{10L}, 1, 20L, false);
            assertFalse(prePass.isEmpty());
            assertEquals(0L, prePass.srcStageMask() & STAGE_ALL_COMMANDS);
            assertEquals(0L, prePass.dstStageMask() & STAGE_ALL_COMMANDS);
            tracker.recordBufferRead(buf);
            tracker.afterRenderPass(new long[]{10L}, 1, 20L);
        }

        // End of CB flushes cleanly and resets all state
        BarrierSpec endCb = tracker.beforeEndCommandBuffer(false);
        assertFalse(endCb.isEmpty());
        assertFalse(tracker.hasDirtyAttachments());
        assertFalse(tracker.hasPendingBufferTransfer());
        assertTrue(tracker.beforeEndCommandBuffer(false).isEmpty());
    }

    @Test
    void multiConsumerSyncedBitmasksPreservePendingWritesForGraphicsAfterComputeOrBlit() {
        ScopedBarrierTracker tracker = new ScopedBarrierTracker();

        // Buffer upload + dirty attachment -> narrow compute barrier MUST NOT erase state for graphics!
        tracker.afterBufferTransfer(100L, 0L, 200L, 0L, 512L, USAGE_VERTEX);
        tracker.afterRenderPass(new long[]{10L}, 1, 20L);

        BarrierSpec toCompute = tracker.beforeCompute(false);
        assertFalse(toCompute.isEmpty());
        assertEquals(STAGE_COMPUTE_SHADER, toCompute.dstStageMask());
        // Second consecutive compute without new writes is already synced
        assertTrue(tracker.beforeCompute(false).isEmpty());

        // Blit after compute still needs its own narrow barrier to STAGE_BLIT
        BarrierSpec toBlit = tracker.beforeSwapchainBlit();
        assertFalse(toBlit.isEmpty());
        assertEquals(STAGE_BLIT, toBlit.dstStageMask());
        assertTrue(tracker.beforeSwapchainBlit().isEmpty());

        // Subsequent graphics pass on different target MUST STILL receive full COPY+ATTACHMENT barrier!
        assertTrue(tracker.hasPendingBufferTransfer());
        assertTrue(tracker.hasDirtyAttachments());
        BarrierSpec toGraphics = tracker.beforeRenderPass(new long[]{30L}, 1, 0L, false);
        assertFalse(toGraphics.isEmpty());
        assertTrue((toGraphics.srcStageMask() & STAGE_COPY) != 0);
        assertTrue((toGraphics.srcStageMask() & ATTACHMENT_STAGES) != 0);
        assertTrue((toGraphics.dstStageMask() & STAGE_VERTEX_ATTRIBUTE_INPUT) != 0);
        assertTrue((toGraphics.dstStageMask() & STAGE_FRAGMENT_SHADER) != 0);
    }

    @Test
    void perImagePendingTextureUploadsOnlySyncMatchingImages() {
        ScopedBarrierTracker tracker = new ScopedBarrierTracker();

        // Upload image A (1001)
        assertTrue(tracker.beforeTextureUpload(10L, 0L, 256L, 1001L, false).isEmpty());
        tracker.afterTextureUpload(1001L);

        // Disjoint upload to image B (1002) needs zero inter-upload barrier
        assertTrue(tracker.beforeTextureUpload(10L, 256L, 256L, 1002L, false).isEmpty());
        tracker.afterTextureUpload(1002L);

        // Second upload to image A (1001) hits WAW and MUST emit COPY -> COPY barrier
        BarrierSpec wawA = tracker.beforeTextureUpload(10L, 512L, 256L, 1001L, false);
        assertFalse(wawA.isEmpty());
        assertEquals(STAGE_COPY, wawA.srcStageMask());
        assertEquals(STAGE_COPY, wawA.dstStageMask());
        assertEquals(ACCESS_TRANSFER_WRITE, wawA.dstAccessMask());
    }

    @Test
    void zeroAllocComputeMethodsMatchBarrierSpecAndRespectStatsGate() {
        VulkanFastPathConfig.statsEnabled = false;
        VulkanFastPathConfig.resetStats();

        ScopedBarrierTracker tracker = new ScopedBarrierTracker();
        assertFalse(tracker.computeBeforeBufferTransfer(100L, 0L, 200L, 0L, 256L, USAGE_VERTEX, false));
        tracker.afterBufferTransfer(100L, 0L, 200L, 0L, 256L, USAGE_VERTEX);

        // With statsEnabled=false, hot-path STAT_* counters stay zero (zero atomic RMW overhead)
        assertEquals(0L, VulkanFastPathConfig.STAT_GLOBAL_BARRIERS_ELIMINATED.get());

        assertTrue(tracker.computeBeforeRenderPass(new long[]{10L}, 1, 20L, false));
        assertEquals(STAGE_COPY, tracker.lastSrcStageMask());
        assertEquals(ACCESS_TRANSFER_WRITE, tracker.lastSrcAccessMask());
        assertEquals(STAGE_VERTEX_ATTRIBUTE_INPUT, tracker.lastDstStageMask());
        assertEquals(ACCESS_VERTEX_ATTRIBUTE_READ, tracker.lastDstAccessMask());
        assertEquals(DEP_NONE, tracker.lastDependencyFlags());

        tracker.afterRenderPass(new long[]{10L}, 1, 20L);
        assertTrue(tracker.computeBeforeRenderPass(new long[]{10L}, 1, 20L, false));
        assertEquals(DEP_BY_REGION_BIT, tracker.lastDependencyFlags());
        assertEquals(ATTACHMENT_STAGES, tracker.lastSrcStageMask());
        assertEquals(0L, VulkanFastPathConfig.STAT_LOCAL_MERGE_BARRIERS.get());
    }

    @Test
    void preservesCrossSubmitEndCommandBufferBarrierForWritesAndReads() {
        ScopedBarrierTracker tracker = new ScopedBarrierTracker();

        // 1. After render pass + swapchain blit flush, ending CB STILL emits scoped barrier
        // because frame N+1 does not GPU-wait on frame N's timeline semaphore on non-serialized queues.
        tracker.afterRenderPass(new long[]{10L}, 1, 20L);
        assertTrue(tracker.computeBeforeSwapchainBlit());
        assertEquals(STAGE_BLIT, tracker.lastDstStageMask());
        assertTrue(tracker.computeBeforeEndCommandBuffer(false, false, true),
                "Post-swapchain-blit CB end must emit scoped barrier for cross-submit ordering");
        assertTrue((tracker.lastSrcStageMask() & ATTACHMENT_STAGES) != 0);
        assertTrue((tracker.lastDstAccessMask() & ACCESS_TRANSFER_WRITE) != 0);
        assertEquals(0L, VulkanFastPathConfig.STAT_END_CB_BARRIERS_ELIDED.get());

        // 2. Post-swapchain-blit with a lingering pending buffer transfer flushes both COPY and ATTACHMENT
        tracker.afterBufferTransfer(100L, 0, 200L, 0, 256, USAGE_VERTEX);
        tracker.afterRenderPass(new long[]{10L}, 1, 0L);
        assertTrue(tracker.computeBeforeSwapchainBlit());
        assertTrue(tracker.computeBeforeEndCommandBuffer(false, false, true),
                "Pending buffer transfer and dirty attachment must both emit scoped barrier");
        assertTrue((tracker.lastSrcStageMask() & STAGE_COPY) != 0);
        assertTrue((tracker.lastSrcStageMask() & ATTACHMENT_STAGES) != 0);

        // 3. Direct submit boundary MUST still emit scoped barrier (timeline signal alone does not order frame N+1)
        tracker.afterRenderPass(new long[]{10L}, 1, 20L);
        assertTrue(tracker.computeBeforeEndCommandBuffer(false, true, false),
                "Submit boundary endCommandBuffer must preserve cross-submit barrier");
        assertTrue((tracker.lastSrcStageMask() & ATTACHMENT_STAGES) != 0);
        assertTrue((tracker.lastDstStageMask() & STAGE_TRANSFER) != 0);
        assertTrue((tracker.lastDstAccessMask() & ATTACHMENT_RW_ACCESS) != 0);
        assertEquals(0L, VulkanFastPathConfig.STAT_END_CB_BARRIERS_ELIDED.get());

        // 4. Mid-submit execute(externalCb) (submitBoundary=false, postSwapchainBlitOnly=false) emits full scoped barrier
        tracker.afterRenderPass(new long[]{10L}, 1, 20L);
        assertTrue(tracker.computeBeforeEndCommandBuffer(false, false, false),
                "Mid-submit non-blit endCommandBuffer must still emit scoped barrier");
        assertEquals(ATTACHMENT_STAGES, tracker.lastSrcStageMask());
    }

    @Test
    void twoSubmitOrderingEmitsExecutionOnlyWarBarrierForTrackedReadsBeforeNextSubmitCopyOrClear() {
        ScopedBarrierTracker tracker = new ScopedBarrierTracker();

        // Submit N: render pass samples texture 42 and reads buffer 99, then ends CB at submit boundary
        // (suppose attachments were already flushed or pass was read-only after prior flush).
        tracker.recordImageSampled(42L);
        tracker.recordBufferRead(99L);

        assertTrue(tracker.computeBeforeEndCommandBuffer(false, true, false),
                "Submit N CB end must emit execution-only WAR barrier for sampled images and read buffers");
        assertEquals(0L, tracker.lastSrcAccessMask(), "Pure WAR barrier must have zero srcAccessMask");
        assertEquals(0L, tracker.lastDstAccessMask(), "Pure WAR barrier must have zero dstAccessMask");
        assertTrue((tracker.lastSrcStageMask() & STAGE_FRAGMENT_SHADER) != 0);
        assertTrue((tracker.lastSrcStageMask() & STAGE_VERTEX_ATTRIBUTE_INPUT) != 0);
        assertTrue((tracker.lastDstStageMask() & STAGE_TRANSFER) != 0);
        assertTrue((tracker.lastDstStageMask() & ATTACHMENT_STAGES) != 0);

        // Submit N+1: tracker was reset at end of Submit N; copy/clear on buffer 99 or image 42
        // is already safely ordered behind Submit N's reads by the end-CB WAR barrier.
        assertFalse(tracker.computeBeforeEndCommandBuffer(false, true, false),
                "Idle CB with no reads or writes must not emit a redundant barrier");
    }

    @Test
    void queueSyncSkipsLockUntilAsyncPresentIsRegistered() {
        VulkanQueueSync.resetEverRegisteredForTest();
        AsyncPresentQueue queue = null;
        try {
            assertFalse(VulkanQueueSync.requiresQueueExternalSync(),
                    "Single-threaded / Polydium PresentThread mode must not require ReentrantLock");
            queue = new AsyncPresentQueue(0x1234L, (sc, sem, idx) -> 0);
            assertTrue(VulkanQueueSync.requiresQueueExternalSync(),
                    "Creating AsyncPresentQueue must latch queue external sync on immediately");
            queue.shutdown();
            queue = null;
            // Monotonic latch stays true to prevent check-then-act races with in-flight workers
            assertTrue(VulkanQueueSync.requiresQueueExternalSync());
        } finally {
            if (queue != null) {
                queue.shutdown();
            }
            VulkanQueueSync.resetEverRegisteredForTest();
        }
    }

    @Test
    void clearPresentedSwapchainImageElidesEndOfCbBarrierWhilePreservingDirtyPersistentImages() {
        ScopedBarrierTracker tracker = new ScopedBarrierTracker();
        long swapImage = 0x5A01L;
        long persistentImage = 0x9E01L;

        // 1. Steady-state direct+ephemeral frame: swapImage written (ephemeral depth passed as 0L)
        tracker.afterRenderPass(new long[]{swapImage}, 1, 0L);
        assertTrue(tracker.hasDirtyAttachments());

        // Presenting swapImage removes it from dirtyAttachments -> end-of-CB emits ZERO barriers!
        assertTrue(tracker.clearPresentedImage(swapImage));
        assertFalse(tracker.hasDirtyAttachments());
        assertFalse(tracker.computeBeforeEndCommandBuffer(false, true, false),
                "Steady-state direct+ephemeral CB end must emit zero barriers after swapImage present");
        assertEquals(1L, VulkanFastPathConfig.STAT_END_CB_BARRIERS_ELIDED.get());

        // 2. Dirty persistent image alongside swapImage: persistent image MUST still get end-of-CB barrier
        tracker.afterRenderPass(new long[]{swapImage, persistentImage}, 2, 0L);
        assertTrue(tracker.clearPresentedImage(swapImage));
        assertTrue(tracker.hasDirtyAttachments());
        assertTrue(tracker.isAttachmentDirtyForShaderRead(persistentImage));
        assertFalse(tracker.isAttachmentDirtyForShaderRead(swapImage));
        assertTrue(tracker.computeBeforeEndCommandBuffer(false, true, false),
                "Dirty persistent attachment must still receive end-of-CB barrier");
        assertTrue((tracker.lastSrcStageMask() & ATTACHMENT_STAGES) != 0);

        // 3. Standalone clear on swapImage only -> clearPresentedImage clears pending texture transfer
        tracker.afterStandaloneClear(swapImage);
        assertTrue(tracker.hasPendingTransfers());
        assertTrue(tracker.clearPresentedImage(swapImage));
        assertFalse(tracker.hasPendingTransfers());
        assertFalse(tracker.computeBeforeEndCommandBuffer(false, true, false));

        // Standalone clear on swapImage + persistentImage -> persistentImage clear stays pending
        tracker.afterStandaloneClear(swapImage);
        tracker.afterStandaloneClear(persistentImage);
        assertTrue(tracker.clearPresentedImage(swapImage));
        assertTrue(tracker.hasPendingTransfers());
        assertTrue(tracker.computeBeforeEndCommandBuffer(false, true, false));
        assertTrue((tracker.lastSrcStageMask() & STAGE_CLEAR) != 0);

        // 4. Overflowed dirtyAttachments stays conservative after clearPresentedImage
        for (int i = 1; i <= 40; i++) {
            tracker.afterRenderPass(new long[]{0x7000L + i}, 1, 0L);
        }
        assertFalse(tracker.clearPresentedImage(swapImage));
        assertTrue(tracker.hasDirtyAttachments());
        assertTrue(tracker.computeBeforeEndCommandBuffer(false, true, false));
    }

    @Test
    void polydiumPresentThreadStandsDownQueueLockMixinsAndKeepsExternalSyncOff() {
        VulkanQueueSync.resetEverRegisteredForTest();
        assertFalse(VulkanQueueSync.requiresQueueExternalSync());

        // Verify BorealiumMixinPlugin stands down queue-sync mixins when Polydium is present
        java.util.function.Predicate<String> hasPolydium = "polydium"::equals;
        java.util.function.Function<String, java.util.Optional<String>> version =
                id -> "polydium".equals(id) ? java.util.Optional.of("1.5.3+26.3") : java.util.Optional.empty();
        assertFalse(org.aurora.borealium.compat.BorealiumMixinPlugin.shouldApplyMixin(
                "org.aurora.borealium.mixin.p2vk.VulkanQueueSubmissionVk2Mixin", hasPolydium, version),
                "VulkanQueueSubmissionVk2Mixin must stand down under Polydium PresentThread");
        assertFalse(org.aurora.borealium.compat.BorealiumMixinPlugin.shouldApplyMixin(
                "org.aurora.borealium.mixin.p2vk.VulkanQueueVk2Mixin", hasPolydium, version),
                "VulkanQueueVk2Mixin must stand down under Polydium PresentThread");
        assertFalse(VulkanQueueSync.requiresQueueExternalSync(),
                "Queue external sync latch must stay false when Polydium PresentThread owns present");
    }
}
