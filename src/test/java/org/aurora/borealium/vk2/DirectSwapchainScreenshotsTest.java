package org.aurora.borealium.vk2;

import org.aurora.borealium.vk2.DirectSwapchainPolicy.Fallback;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class DirectSwapchainScreenshotsTest {
    @BeforeEach
    @AfterEach
    void reset() {
        VulkanFastPathConfig.resetDefaults();
        DirectSwapchain.resetForTesting();
        DirectSwapchain.setConfiguredForTesting(true);
        DirectSwapchainScreenshots.resetForTesting();
    }

    private static Fallback begin() {
        return DirectSwapchain.beginFrame(DirectSwapchainPolicyTest.allClear(), 1L, 2L);
    }

    @Test
    void runsAtOnceWhenTheMainTargetIsCurrent() {
        assertFalse(DirectSwapchainScreenshots.deferMainTarget(null, 1, image -> { }));
        assertFalse(DirectSwapchainScreenshots.hasPending());
    }

    @Test
    void waitsForAnOffscreenFrameAfterADirectOne() {
        begin();
        DirectSwapchain.activate(3L, 4L, 64, 64);
        DirectSwapchain.finishFrame();
        assertTrue(DirectSwapchainScreenshots.deferMainTarget(null, 1, image -> { }));
        assertTrue(DirectSwapchainScreenshots.hasPending());
    }

    @Test
    void anArmedFrameIsTurnedOffscreenInTime() {
        begin();
        assertFalse(DirectSwapchainScreenshots.deferMainTarget(null, 1, image -> { }));
        assertEquals(DirectSwapchain.Phase.IDLE, DirectSwapchain.phase());
        assertEquals(Fallback.SCREENSHOT, DirectSwapchain.lastFallback());
    }

    @Test
    void waitsWhenTheFrameIsAlreadyDirect() {
        begin();
        DirectSwapchain.activate(3L, 4L, 64, 64);
        assertTrue(DirectSwapchainScreenshots.deferMainTarget(null, 1, image -> { }));
        DirectSwapchainScreenshots.replay();
        DirectSwapchain.finishFrame();
        DirectSwapchainScreenshots.replay();
        assertTrue(DirectSwapchainScreenshots.hasPending(), "no replay until an offscreen frame was drawn");
    }
}
