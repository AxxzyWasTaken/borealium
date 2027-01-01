package org.aurora.borealium.vk2;

import com.mojang.renderpearl.api.device.GpuSurface;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit and TLA+-aligned pipeline simulation tests for {@link AdaptiveInFlightPolicy} (Wave 11B).
 */
class AdaptiveInFlightPolicyTest {

    @BeforeEach
    void setUp() {
        VulkanFastPathConfig.resetDefaults();
        AdaptiveInFlightPolicy.resetForTesting();
    }

    @AfterEach
    void tearDown() {
        AdaptiveInFlightPolicy.resetForTesting();
        VulkanFastPathConfig.resetDefaults();
    }

    @Test
    void selectsLag3OnlyWhenUncappedAndAtLeast4SwapchainImages() {
        // Uncapped modes with >= 4 swapchain images -> L = 3
        assertEquals(3L, AdaptiveInFlightPolicy.selectInFlightLag(
                true, 3, 4, 4, GpuSurface.PresentMode.IMMEDIATE, 4));
        assertEquals(3L, AdaptiveInFlightPolicy.selectInFlightLag(
                true, 3, 4, 4, GpuSurface.PresentMode.IMMEDIATE, 5));
        assertEquals(3L, AdaptiveInFlightPolicy.selectInFlightLag(
                true, 3, 4, 4, GpuSurface.PresentMode.MAILBOX, 4));
        assertEquals(3L, AdaptiveInFlightPolicy.selectInFlightLag(
                true, 3, 4, 4, GpuSurface.PresentMode.MAILBOX, 6));

        // FIFO / VSync / FIFO_RELAXED / null -> L = 2 even with >= 4 images
        assertEquals(2L, AdaptiveInFlightPolicy.selectInFlightLag(
                true, 3, 4, 4, GpuSurface.PresentMode.FIFO, 4));
        assertEquals(2L, AdaptiveInFlightPolicy.selectInFlightLag(
                true, 3, 4, 4, GpuSurface.PresentMode.FIFO, 5));
        assertEquals(2L, AdaptiveInFlightPolicy.selectInFlightLag(
                true, 3, 4, 4, GpuSurface.PresentMode.FIFO_RELAXED, 5));
        assertEquals(2L, AdaptiveInFlightPolicy.selectInFlightLag(
                true, 3, 4, 4, null, 5));

        // < 4 swapchain images -> L = 2 even in IMMEDIATE / MAILBOX
        assertEquals(2L, AdaptiveInFlightPolicy.selectInFlightLag(
                true, 3, 4, 4, GpuSurface.PresentMode.IMMEDIATE, 3));
        assertEquals(2L, AdaptiveInFlightPolicy.selectInFlightLag(
                true, 3, 4, 4, GpuSurface.PresentMode.MAILBOX, 3));
        assertEquals(2L, AdaptiveInFlightPolicy.selectInFlightLag(
                true, 3, 4, 4, GpuSurface.PresentMode.IMMEDIATE, 2));
        assertEquals(2L, AdaptiveInFlightPolicy.selectInFlightLag(
                true, 3, 4, 4, GpuSurface.PresentMode.IMMEDIATE, 0));

        // Kill-switch -> L = 2
        assertEquals(2L, AdaptiveInFlightPolicy.selectInFlightLag(
                false, 3, 4, 4, GpuSurface.PresentMode.IMMEDIATE, 5));

        // Insufficient ring allocations -> L = 2 (prevents VUID-vkAcquireNextImageKHR-semaphore-01779
        // and MappableRingBuffer silent collapse)
        assertEquals(2L, AdaptiveInFlightPolicy.selectInFlightLag(
                true, 2, 4, 4, GpuSurface.PresentMode.IMMEDIATE, 5));
        assertEquals(2L, AdaptiveInFlightPolicy.selectInFlightLag(
                true, 3, 2, 4, GpuSurface.PresentMode.IMMEDIATE, 5));
        assertEquals(2L, AdaptiveInFlightPolicy.selectInFlightLag(
                true, 3, 3, 4, GpuSurface.PresentMode.IMMEDIATE, 5));
        assertEquals(2L, AdaptiveInFlightPolicy.selectInFlightLag(
                true, 3, 4, 3, GpuSurface.PresentMode.IMMEDIATE, 5));
    }

    @Test
    void widensAcquireSemaphoresAndMappableRingBufferToAtLeast4() {
        assertTrue(AdaptiveInFlightPolicy.isStartupEnabled());
        assertEquals(3, AdaptiveInFlightPolicy.startupEncoderRingDepth());
        assertEquals(4, AdaptiveInFlightPolicy.startupAcquireSemaphoreCount());
        assertEquals(4, AdaptiveInFlightPolicy.startupMappableRingBufferSlots());

        assertTrue(AdaptiveInFlightPolicy.acquireSemaphoreCount(true) >= 4);
        assertTrue(AdaptiveInFlightPolicy.mappableRingBufferSlots(true) >= 4);
        assertEquals(2, AdaptiveInFlightPolicy.encoderRingDepth(false));
        assertEquals(2, AdaptiveInFlightPolicy.acquireSemaphoreCount(false));
        assertEquals(3, AdaptiveInFlightPolicy.mappableRingBufferSlots(false));
    }

    @Test
    void liveSurfaceStateAndRuntimeKillSwitchToggleCleanlyBetween3And2() {
        // Unconfigured surface starts safely at L = 2
        assertFalse(AdaptiveInFlightPolicy.isSurfaceTripleEligible());
        assertEquals(2L, AdaptiveInFlightPolicy.selectInFlightLag(3));

        // Uncapped Wayland swapchain (5 images, 4 acquire semaphores) -> L = 3
        AdaptiveInFlightPolicy.updateSurfaceState(GpuSurface.PresentMode.IMMEDIATE, 5, 4);
        assertTrue(AdaptiveInFlightPolicy.isSurfaceTripleEligible());
        assertEquals(3L, AdaptiveInFlightPolicy.selectInFlightLag(3));
        assertEquals(2L, AdaptiveInFlightPolicy.selectInFlightLag(2));

        // Runtime kill-switch drops immediately to L = 2 and re-enables cleanly to L = 3
        VulkanFastPathConfig.adaptiveTripleInFlight = false;
        assertEquals(2L, AdaptiveInFlightPolicy.selectInFlightLag(3));
        VulkanFastPathConfig.adaptiveTripleInFlight = true;
        assertEquals(3L, AdaptiveInFlightPolicy.selectInFlightLag(3));

        // Master config disable also forces L = 2
        VulkanFastPathConfig.enabled = false;
        assertEquals(2L, AdaptiveInFlightPolicy.selectInFlightLag(3));
        VulkanFastPathConfig.enabled = true;
        assertEquals(3L, AdaptiveInFlightPolicy.selectInFlightLag(3));

        // VSync toggle (IMMEDIATE -> FIFO with 3 images -> MAILBOX with 4 images -> destroy)
        AdaptiveInFlightPolicy.updateSurfaceState(GpuSurface.PresentMode.FIFO, 3, 4);
        assertFalse(AdaptiveInFlightPolicy.isSurfaceTripleEligible());
        assertEquals(2L, AdaptiveInFlightPolicy.selectInFlightLag(3));

        AdaptiveInFlightPolicy.updateSurfaceState(GpuSurface.PresentMode.MAILBOX, 4, 4);
        assertTrue(AdaptiveInFlightPolicy.isSurfaceTripleEligible());
        assertEquals(3L, AdaptiveInFlightPolicy.selectInFlightLag(3));

        // Swapchain teardown immediately reverts to L = 2
        AdaptiveInFlightPolicy.clearSurfaceState();
        assertFalse(AdaptiveInFlightPolicy.isSurfaceTripleEligible());
        assertEquals(2L, AdaptiveInFlightPolicy.selectInFlightLag(3));
    }

    @Test
    void runtimeToggle3To2AndBackPreservesAllPipelineInvariantsWithoutMappableRingCollapse() {
        final int kPools = AdaptiveInFlightPolicy.encoderRingDepth(true); // 3
        final int aSems = AdaptiveInFlightPolicy.acquireSemaphoreCount(true); // 4
        final int mRing = AdaptiveInFlightPolicy.mappableRingBufferSlots(true); // 4

        long currentSubmitIndex = 2L;
        long gpuCompleted = 1L; // submitSemaphore initialValue = currentSubmitIndex - 1 = 1

        long[] poolLastSubmit = new long[kPools];
        long[] destroyBucketLastSubmit = new long[kPools];
        long[] acqSemLastSubmit = new long[aSems];
        long[] mrbFenceSubmit = new long[mRing];

        int destroyIdx = 0;
        int acqIdx = 0;
        int mrbCur = 0;
        int mrbBlockingStalls = 0;

        // Simulate 300 frames with live uncapped <-> FIFO & kill-switch toggles
        for (int frame = 0; frame < 300; frame++) {
            boolean uncapped = (frame / 17) % 2 == 0;
            boolean killSwitchOff = (frame % 41) >= 35;
            GpuSurface.PresentMode mode = uncapped
                    ? ((frame & 1) == 0 ? GpuSurface.PresentMode.IMMEDIATE : GpuSurface.PresentMode.MAILBOX)
                    : GpuSurface.PresentMode.FIFO;
            int swapImages = uncapped ? 5 : 3;

            AdaptiveInFlightPolicy.updateSurfaceState(mode, swapImages, aSems);
            VulkanFastPathConfig.adaptiveTripleInFlight = !killSwitchOff;

            // 1. Frame N begins: MappableRingBuffer.currentBuffer() checks fence on mrbCur
            if (mrbFenceSubmit[mrbCur] > gpuCompleted) {
                mrbBlockingStalls++;
                gpuCompleted = mrbFenceSubmit[mrbCur];
            }
            mrbFenceSubmit[mrbCur] = 0L;

            // 2. acquireNextTexture() advances acquire semaphore ring (must not still be pending)
            acqIdx = (acqIdx + 1) % aSems;
            assertTrue(
                    acqSemLastSubmit[acqIdx] <= gpuCompleted,
                    "VUID-vkAcquireNextImageKHR-semaphore-01779 violated at frame " + frame
                            + " sem=" + acqIdx + " lastSubmit=" + acqSemLastSubmit[acqIdx]
                            + " gpuCompleted=" + gpuCompleted);

            // 3. Record frame N commands into currentCommandPool() and destroyQueue bucket
            int poolIdx = (int) (currentSubmitIndex % kPools);
            assertTrue(
                    poolLastSubmit[poolIdx] <= gpuCompleted,
                    "Command pool reused while in flight at frame " + frame);
            poolLastSubmit[poolIdx] = currentSubmitIndex;
            destroyBucketLastSubmit[destroyIdx] = currentSubmitIndex;
            acqSemLastSubmit[acqIdx] = currentSubmitIndex;

            // 4. encoder.submit(): increment currentSubmitIndex, then await (currentSubmitIndex - L)
            currentSubmitIndex++;
            long lag = AdaptiveInFlightPolicy.selectInFlightLag(kPools);
            long expectedLag = (uncapped && !killSwitchOff) ? 3L : 2L;
            assertEquals(expectedLag, lag, "Unexpected lag at frame " + frame);

            long waitTarget = currentSubmitIndex - lag;
            if (waitTarget > gpuCompleted) {
                // Simulate GPU completing just up to waitTarget (worst-case minimum progress)
                gpuCompleted = waitTarget;
            }

            // 5. Post-submit reset of next pool & rotation of destruction queue
            int nextPoolIdx = (int) (currentSubmitIndex % kPools);
            assertTrue(
                    poolLastSubmit[nextPoolIdx] <= gpuCompleted,
                    "Pool reset while in flight after toggle at frame " + frame
                            + " pool=" + nextPoolIdx + " lastSubmit=" + poolLastSubmit[nextPoolIdx]
                            + " gpuCompleted=" + gpuCompleted);
            destroyIdx = (destroyIdx + 1) % kPools;
            assertTrue(
                    destroyBucketLastSubmit[destroyIdx] <= gpuCompleted,
                    "DestructionQueue destroyed resource while in flight at frame " + frame);

            // 6. Post-submit DynamicGpuData.reset() / LevelRenderer.endFrame() calls
            // MappableRingBuffer.rotate() AFTER currentSubmitIndex was incremented (+1 off-by-one!)
            mrbFenceSubmit[mrbCur] = currentSubmitIndex;
            mrbCur = (mrbCur + 1) % mRing;
        }

        assertEquals(0, mrbBlockingStalls,
                "MappableRingBuffer with 4 slots must never stall or collapse K=3 back to K=2");
    }

    @Test
    void mappableRingBuffer3SlotsWouldCollapseK3While4SlotsNeverCollapses() {
        assertTrue(simulateMappableRingStallsAtLag3(3, 60) > 50,
                "3-slot MappableRingBuffer with +1 post-submit fence collapses K=3 back to K=2");
        assertEquals(0, simulateMappableRingStallsAtLag3(4, 60),
                "4-slot MappableRingBuffer eliminates +1 off-by-one collapse under K=3");
    }

    private static int simulateMappableRingStallsAtLag3(int mappableSlots, int frames) {
        long currentSubmitIndex = 2L;
        long gpuCompleted = 1L;
        long[] fences = new long[mappableSlots];
        int cur = 0;
        int stalls = 0;
        for (int f = 0; f < frames; f++) {
            if (fences[cur] > gpuCompleted) {
                stalls++;
                gpuCompleted = fences[cur];
            }
            fences[cur] = 0L;
            currentSubmitIndex++;
            long waitTarget = currentSubmitIndex - 3L;
            if (waitTarget > gpuCompleted) {
                gpuCompleted = waitTarget;
            }
            // Post-submit rotate() creates fence stamped with incremented currentSubmitIndex (+1!)
            fences[cur] = currentSubmitIndex;
            cur = (cur + 1) % mappableSlots;
        }
        return stalls;
    }

    @Test
    void encoderDirectUmaFallbackChecksCoordinatorPendingPostSubmit() throws IOException {
        String encoderMixin = Files.readString(Path.of(
                "src/main/java/org/aurora/borealium/mixin/p2vk/VulkanCommandEncoderVk2Mixin.java"));
        assertTrue(
                encoderMixin.contains("if (!uploaded && PresentOrderCoordinator.INSTANCE.hasPendingPostSubmit())"),
                "Direct UMA ring fallback must check PresentOrderCoordinator.INSTANCE.hasPendingPostSubmit()");
        assertFalse(
                encoderMixin.contains("if (!uploaded && this.vk2$deferringPostSubmit)"),
                "Latent vk2$deferringPostSubmit check outside submit() must be removed");
    }
}
