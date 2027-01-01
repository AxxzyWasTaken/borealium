package org.aurora.borealium.vk2;

import org.aurora.borealium.vk2.DirectSwapchain.Phase;
import org.aurora.borealium.vk2.DirectSwapchainPolicy.Fallback;
import org.aurora.borealium.vk2.DirectSwapchainPolicy.FrameState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class DirectSwapchainTest {
    private static final long MAIN = 0x100L;
    private static final long MAIN_VIEW = 0x101L;
    private static final long DEPTH = 0x200L;
    private static final long SWAP = 0x300L;
    private static final long SWAP_VIEW = 0x301L;
    private static final long OTHER = 0x400L;

    @BeforeEach
    @AfterEach
    void reset() {
        VulkanFastPathConfig.resetDefaults();
        DirectSwapchain.resetForTesting();
        DirectSwapchain.setConfiguredForTesting(true);
    }

    private static Fallback begin() {
        Fallback result = DirectSwapchain.beginFrame(DirectSwapchainPolicyTest.allClear(), MAIN, DEPTH);
        DirectSwapchain.onRenderStart();
        return result;
    }

    private static void directFrame() {
        assertEquals(Fallback.NONE, begin());
        DirectSwapchain.activate(SWAP, SWAP_VIEW, 640, 480);
        DirectSwapchain.finishFrame();
    }

    @Test
    void attachmentsAreSubstitutedOnlyWhileActive() {
        assertEquals(Fallback.NONE, begin());
        assertEquals(Phase.ARMED, DirectSwapchain.phase());
        assertEquals(MAIN, DirectSwapchain.attachmentImage(MAIN));

        DirectSwapchain.activate(SWAP, SWAP_VIEW, 640, 480);
        assertTrue(DirectSwapchain.isActive());
        assertEquals(SWAP, DirectSwapchain.attachmentImage(MAIN));
        assertEquals(SWAP_VIEW, DirectSwapchain.attachmentView(MAIN_VIEW, MAIN));
        assertEquals(OTHER, DirectSwapchain.attachmentImage(OTHER));
        assertEquals(0x401L, DirectSwapchain.attachmentView(0x401L, OTHER));
        assertEquals(DEPTH, DirectSwapchain.attachmentImage(DEPTH), "main depth stays the real attachment");
        assertEquals(480, DirectSwapchain.framebufferHeight());
        assertEquals(640, DirectSwapchain.framebufferWidth());

        DirectSwapchain.setPassFlipped(true);
        DirectSwapchain.finishFrame();
        assertEquals(Phase.IDLE, DirectSwapchain.phase());
        assertFalse(DirectSwapchain.passFlipped());
        assertEquals(MAIN, DirectSwapchain.attachmentImage(MAIN));
    }

    @Test
    void activatingAnUnarmedFrameIsABug() {
        assertThrows(IllegalStateException.class, () -> DirectSwapchain.activate(SWAP, SWAP_VIEW, 640, 480));
    }

    @Test
    void mainStaysStaleUntilAnOffscreenFrameRedrawsIt() {
        directFrame();
        assertTrue(DirectSwapchain.isMainStale());
        assertTrue(DirectSwapchain.isStaleMainColor(MAIN));
        assertFalse(DirectSwapchain.isStaleMainColor(OTHER));
        assertTrue(DirectSwapchain.isMainDepthFlipped());
        assertTrue(DirectSwapchain.isUnexpectedDepthRead(DEPTH));
        DirectSwapchain.setFlippedDepthReadAllowed(true);
        assertFalse(DirectSwapchain.isUnexpectedDepthRead(DEPTH));
        DirectSwapchain.setFlippedDepthReadAllowed(false);

        FrameState blur = DirectSwapchainPolicyTest.allClear();
        blur.menuBlur = true;
        assertEquals(Fallback.MENU_BLUR, DirectSwapchain.beginFrame(blur, MAIN, DEPTH));
        assertTrue(DirectSwapchain.isMainStale(), "nothing has been redrawn yet");
        DirectSwapchain.onRenderStart();
        assertFalse(DirectSwapchain.isMainStale());
        assertFalse(DirectSwapchain.isMainDepthFlipped());
    }

    @Test
    void disarmingFallsBackForThisFrameOnly() {
        begin();
        DirectSwapchain.disarm(Fallback.ACQUIRE_FAILED);
        assertEquals(Phase.IDLE, DirectSwapchain.phase());
        assertEquals(Fallback.ACQUIRE_FAILED, DirectSwapchain.lastFallback());
        assertEquals(MAIN, DirectSwapchain.attachmentImage(MAIN));
        assertEquals(Fallback.NONE, begin());
    }

    @Test
    void disarmDoesNothingToAnActiveFrame() {
        begin();
        DirectSwapchain.activate(SWAP, SWAP_VIEW, 640, 480);
        DirectSwapchain.disarm(Fallback.NO_MAIN_PASS);
        assertTrue(DirectSwapchain.isActive());
    }

    @Test
    void unexpectedAccessCoolsDownAndEscalates() {
        begin();
        DirectSwapchain.reportUnexpectedAccess(Fallback.MAIN_SAMPLED);
        DirectSwapchain.reportUnexpectedAccess(Fallback.MAIN_SAMPLED);
        assertEquals(DirectSwapchain.COOLDOWN_FRAMES, DirectSwapchain.cooldownForTesting(),
                "several reads in one frame count once");
        DirectSwapchain.disarm(Fallback.MAIN_SAMPLED);

        for (int i = 0; i < DirectSwapchain.COOLDOWN_FRAMES; i++) {
            assertEquals(Fallback.COOLDOWN, begin());
        }
        assertEquals(Fallback.NONE, begin());

        DirectSwapchain.reportUnexpectedAccess(Fallback.MAIN_SAMPLED);
        assertEquals(DirectSwapchain.COOLDOWN_FRAMES * 2, DirectSwapchain.cooldownForTesting());
        for (int i = 0; i < 30; i++) {
            DirectSwapchain.disarm(Fallback.MAIN_SAMPLED);
            begin();
            DirectSwapchain.reportUnexpectedAccess(Fallback.MAIN_SAMPLED);
        }
        assertEquals(DirectSwapchain.MAX_COOLDOWN_FRAMES, DirectSwapchain.cooldownForTesting());
    }

    @Test
    void anAbandonedFrameIsCleanedUpAndCoolsDown() {
        begin();
        DirectSwapchain.activate(SWAP, SWAP_VIEW, 640, 480);
        DirectSwapchain.markAcquiredHere();
        // No present: the render loop threw. The next frame starts clean and offscreen.
        assertEquals(Fallback.COOLDOWN, begin());
        assertEquals(Phase.IDLE, DirectSwapchain.phase());
        assertFalse(DirectSwapchain.ignoresSurfaceCalls());
        assertEquals(MAIN, DirectSwapchain.attachmentImage(MAIN));
        assertEquals(DirectSwapchain.COOLDOWN_FRAMES - 1, DirectSwapchain.cooldownForTesting());
    }

    @Test
    void incompatiblePipelineBlocksUntilItIsDestroyed() {
        Object pipeline = new Object();
        DirectSwapchain.markIncompatible(pipeline, "reads gl_FragCoord.y");
        assertEquals(Fallback.INCOMPATIBLE, begin());
        assertTrue(DirectSwapchain.statusText().contains("reads gl_FragCoord.y"));
        DirectSwapchain.onPipelineDestroyed(new Object());
        assertEquals(Fallback.INCOMPATIBLE, begin());
        DirectSwapchain.onPipelineDestroyed(pipeline);
        assertEquals(Fallback.NONE, begin());

        DirectSwapchain.markIncompatible(null, "variant failed to compile");
        DirectSwapchain.onPipelineDestroyed(pipeline);
        DirectSwapchain.onPipelineDestroyed(null);
        DirectSwapchain.disarm(Fallback.NO_MAIN_PASS);
        assertEquals(Fallback.INCOMPATIBLE, begin(), "without an owner the block is permanent");
    }

    @Test
    void earlyAcquireMutesSurfaceCallsUntilTheBlit() {
        begin();
        DirectSwapchain.markAcquiredHere();
        assertTrue(DirectSwapchain.ignoresSurfaceCalls());
        DirectSwapchain.noteReconfigureSkipped();
        DirectSwapchain.releaseSurface();
        assertFalse(DirectSwapchain.ignoresSurfaceCalls());
        assertTrue(DirectSwapchain.isReconfigurePending());
        DirectSwapchain.noteReconfigured();
        assertFalse(DirectSwapchain.isReconfigurePending());
    }

    @Test
    void runtimeSwitchTurnsItOff() {
        VulkanFastPathConfig.disableAll();
        assertEquals(Fallback.RUNTIME_OFF, begin());
    }

    @Test
    void statusCountsFrames() {
        directFrame();
        directFrame();
        assertEquals("directSwap=ON (2/2 frames)", DirectSwapchain.statusText());
        FrameState screenshot = DirectSwapchainPolicyTest.allClear();
        screenshot.screenshotPending = true;
        DirectSwapchain.beginFrame(screenshot, MAIN, DEPTH);
        assertEquals("directSwap=offscreen (2/3 frames, screenshot pending)", DirectSwapchain.statusText());
        DirectSwapchain.setConfiguredForTesting(false);
        assertEquals("directSwap=off", DirectSwapchain.statusText());
    }

    @Test
    void publishedFormatIsThePipelineVariantKey() {
        assertEquals(org.lwjgl.vulkan.VK10.VK_FORMAT_B8G8R8A8_UNORM, DirectSwapchain.swapchainFormat());
        DirectSwapchain.publishSwapchainFormat(org.lwjgl.vulkan.VK10.VK_FORMAT_R8G8B8A8_UNORM);
        assertEquals(DirectSwapchain.VK_FORMAT_R8G8B8A8_UNORM, DirectSwapchain.swapchainFormat());
    }

    @Test
    void nextCooldownResetsAfterSustainedCleanDirectFrames() {
        // Escalate nextCooldown several times (simulating a world-join burst).
        for (int i = 0; i < 4; i++) {
            assertEquals(Fallback.NONE, begin());
            DirectSwapchain.reportUnexpectedAccess(Fallback.MAIN_SAMPLED);
            DirectSwapchain.disarm(Fallback.MAIN_SAMPLED);
            int cd = DirectSwapchain.cooldownForTesting();
            for (int f = 0; f < cd; f++) {
                assertEquals(Fallback.COOLDOWN, begin());
            }
        }
        assertTrue(DirectSwapchain.nextCooldownForTesting() > DirectSwapchain.COOLDOWN_FRAMES);

        // Sustained clean direct frames reset nextCooldown back to COOLDOWN_FRAMES.
        for (int i = 0; i < DirectSwapchain.COOLDOWN_RESET_CLEAN_FRAMES; i++) {
            directFrame();
        }
        assertEquals(DirectSwapchain.COOLDOWN_FRAMES, DirectSwapchain.nextCooldownForTesting());

        // A later transient unexpected access only cools down for COOLDOWN_FRAMES, not an old cap.
        assertEquals(Fallback.NONE, begin());
        DirectSwapchain.reportUnexpectedAccess(Fallback.MAIN_SAMPLED);
        assertEquals(DirectSwapchain.COOLDOWN_FRAMES, DirectSwapchain.cooldownForTesting());
    }

    @Test
    void activeReadsDuringCooldownHoldOffWithoutEscalating() {
        assertEquals(Fallback.NONE, begin());
        DirectSwapchain.activate(SWAP, SWAP_VIEW, 640, 480);
        DirectSwapchain.observeMainColorRead(MAIN);
        DirectSwapchain.reportUnexpectedAccess(Fallback.MAIN_SAMPLED);
        DirectSwapchain.finishFrame();

        int expectedNextAfterFirst = DirectSwapchain.COOLDOWN_FRAMES * 2;
        assertEquals(expectedNextAfterFirst, DirectSwapchain.nextCooldownForTesting());

        // Simulate a 600-frame (~275 ms @ 2185 FPS) fade reading mainColor every offscreen frame.
        // Without active-read hold, cooldown would expire at frame 120 and escalate repeatedly.
        for (int f = 0; f < 600; f++) {
            assertEquals(Fallback.COOLDOWN, begin());
            DirectSwapchain.observeMainColorRead(MAIN);
        }
        assertEquals(expectedNextAfterFirst, DirectSwapchain.nextCooldownForTesting(),
                "continuous offscreen reads must not bounce into ACTIVE or escalate nextCooldown");

        // Once reads stop, cooldown finishes after COOLDOWN_QUIET_FRAMES quiet frames.
        for (int f = 0; f < DirectSwapchain.COOLDOWN_QUIET_FRAMES; f++) {
            assertEquals(Fallback.COOLDOWN, begin());
        }
        assertEquals(Fallback.NONE, begin());
    }

    @Test
    void highFpsGameplayWithChatAndWorldJoinStaysOver99PercentDirect() {
        // 1. World join triggers an initial MAIN_SAMPLED burst that escalates cooldown.
        assertEquals(Fallback.NONE, begin());
        DirectSwapchain.activate(SWAP, SWAP_VIEW, 3456, 2234);
        DirectSwapchain.reportUnexpectedAccess(Fallback.MAIN_SAMPLED);
        DirectSwapchain.finishFrame();
        for (int f = 0; f < DirectSwapchain.COOLDOWN_FRAMES; f++) {
            assertEquals(Fallback.COOLDOWN, begin());
        }
        // Stabilize in world (1000 clean direct frames -> resets nextCooldown).
        for (int f = 0; f < 1000; f++) {
            directFrame();
        }

        // 2. Simulate 7 seconds @ 2,185 FPS (15,300 frames) with a quick ChatScreen open/close
        //    under a blur mod where ChatScreen does NOT blur mainColor.
        DirectSwapchainPolicy.ScreenBlurGate gate = new DirectSwapchainPolicy.ScreenBlurGate();
        long startDirect = DirectSwapchain.framesDirect();
        long startTotal = DirectSwapchain.framesTotal();
        long nsPerFrame = 1_000_000_000L / 2185L;
        long t = 10_000_000_000L;
        int windowFrames = 15_300;
        for (int f = 0; f < windowFrames; f++) {
            boolean chatOpen = (f >= 100 && f < 120); // brief chat open/enter
            boolean readPrev = DirectSwapchain.wasMainColorReadSinceLastBegin();
            FrameState s = DirectSwapchainPolicyTest.allClear();
            s.menuBlur = gate.update(true, chatOpen, readPrev, t);
            Fallback res = DirectSwapchain.beginFrame(s, MAIN, DEPTH);
            DirectSwapchain.onRenderStart();
            if (res == Fallback.NONE) {
                DirectSwapchain.activate(SWAP, SWAP_VIEW, 3456, 2234);
                DirectSwapchain.finishFrame();
            }
            t += nsPerFrame;
        }
        long deltaDirect = DirectSwapchain.framesDirect() - startDirect;
        long deltaTotal = DirectSwapchain.framesTotal() - startTotal;
        double ratio = (double) deltaDirect / deltaTotal;
        assertEquals(windowFrames, deltaTotal);
        assertTrue(ratio >= 0.99, "Expected >=99% direct frames in gameplay, got " + (ratio * 100.0) + "%");
    }

    @Test
    void transientMainSampledRecoversBackToActiveAndLogsResumed() {
        // Become ACTIVE first.
        directFrame();
        assertEquals(0, DirectSwapchain.resumedLogCountForTesting());

        // Transient MAIN_SAMPLED during an active frame.
        assertEquals(Fallback.NONE, begin());
        DirectSwapchain.activate(SWAP, SWAP_VIEW, 3428, 2124);
        DirectSwapchain.observeMainColorRead(MAIN);
        DirectSwapchain.reportUnexpectedAccess(Fallback.MAIN_SAMPLED);
        DirectSwapchain.finishFrame();

        // Cooldown expires cleanly once reads stop.
        for (int f = 0; f < DirectSwapchain.COOLDOWN_FRAMES; f++) {
            assertEquals(Fallback.COOLDOWN, begin());
        }
        // Recovery back to ACTIVE logs RESUMED cleanly.
        assertEquals(Fallback.NONE, begin());
        DirectSwapchain.activate(SWAP, SWAP_VIEW, 3428, 2124);
        DirectSwapchain.finishFrame();
        assertEquals(1, DirectSwapchain.resumedLogCountForTesting());
    }

    @Test
    void pinnedCooldownProbesWithoutEscalatingAndEscapesOffscreenOnlyLockout() {
        directFrame();
        assertEquals(Fallback.NONE, begin());
        DirectSwapchain.activate(SWAP, SWAP_VIEW, 3428, 2124);
        DirectSwapchain.observeMainColorRead(MAIN);
        DirectSwapchain.reportUnexpectedAccess(Fallback.MAIN_SAMPLED);
        DirectSwapchain.finishFrame();

        int nextAfterFirst = DirectSwapchain.nextCooldownForTesting();
        assertEquals(DirectSwapchain.COOLDOWN_FRAMES * 2, nextAfterFirst);

        // Drain initial cooldown down to pinned hold (COOLDOWN_QUIET_FRAMES - 1) while reads persist.
        int drainFrames = DirectSwapchain.COOLDOWN_FRAMES - (DirectSwapchain.COOLDOWN_QUIET_FRAMES - 1);
        for (int f = 0; f < drainFrames; f++) {
            assertEquals(Fallback.COOLDOWN, begin());
            DirectSwapchain.observeMainColorRead(MAIN);
        }

        // Hold pinned for PINNED_COOLDOWN_PROBE_FRAMES - 1 frames -> stays offscreen.
        for (int f = 0; f < DirectSwapchain.PINNED_COOLDOWN_PROBE_FRAMES - 1; f++) {
            assertEquals(Fallback.COOLDOWN, begin());
            DirectSwapchain.observeMainColorRead(MAIN);
        }

        // Next frame issues a single non-escalating recovery probe!
        assertEquals(Fallback.NONE, begin(), "Must probe after PINNED_COOLDOWN_PROBE_FRAMES to escape sticky lock-out");
        DirectSwapchain.activate(SWAP, SWAP_VIEW, 3428, 2124);
        // Case A: if a true per-frame reader STILL reads in direct mode, return to quiet hold WITHOUT escalating nextCooldown.
        DirectSwapchain.observeMainColorRead(MAIN);
        DirectSwapchain.reportUnexpectedAccess(Fallback.MAIN_SAMPLED);
        DirectSwapchain.finishFrame();
        assertEquals(nextAfterFirst, DirectSwapchain.nextCooldownForTesting(),
                "Failed recovery probe must NOT escalate nextCooldown");
        assertEquals(DirectSwapchain.COOLDOWN_QUIET_FRAMES - 1, DirectSwapchain.cooldownForTesting());

        // Case B: another PINNED_COOLDOWN_PROBE_FRAMES later, an offscreen-only reader does NOT fire during direct mode ->
        // Direct-to-swapchain recovers permanently back to ACTIVE!
        for (int f = 0; f < DirectSwapchain.PINNED_COOLDOWN_PROBE_FRAMES - 1; f++) {
            assertEquals(Fallback.COOLDOWN, begin());
            DirectSwapchain.observeMainColorRead(MAIN);
        }
        assertEquals(Fallback.NONE, begin());
        DirectSwapchain.activate(SWAP, SWAP_VIEW, 3428, 2124);
        DirectSwapchain.finishFrame();
        assertEquals(Fallback.NONE, begin(), "Clean probe must keep Direct-to-swapchain permanently ACTIVE");
        DirectSwapchain.activate(SWAP, SWAP_VIEW, 3428, 2124);
        DirectSwapchain.finishFrame();
    }

    @Test
    void benchTelemetryFormatsCallerOnceAndReasonCounts() {
        directFrame();
        DirectSwapchain.recordFallbackCountForTesting(Fallback.MAIN_SAMPLED);
        DirectSwapchain.recordFallbackCountForTesting(Fallback.COOLDOWN);
        DirectSwapchain.reportMainSampledCallerOnce(
                "shader-sample", "GUI Blur", "minecraft:pipeline/blur", "com.mod.Blur#draw:42");
        // Second call must be ignored (one-shot per process).
        DirectSwapchain.reportMainSampledCallerOnce(
                "copyTextureToTexture", "Other", "other:pipe", "com.mod.Other#copy:10");

        assertTrue(DirectSwapchain.hasLoggedMainSampledCaller());
        assertTrue(DirectSwapchain.lastMainSampledCaller().contains("kind=shader-sample"));
        assertTrue(DirectSwapchain.lastMainSampledCaller().contains("pass=GUI Blur"));
        assertTrue(DirectSwapchain.lastMainSampledCaller().contains("pipeline=minecraft:pipeline/blur"));
        assertTrue(DirectSwapchain.lastMainSampledCaller().contains("caller=com.mod.Blur#draw:42"));

        String summary = DirectSwapchain.formatBenchTelemetrySummary();
        assertTrue(summary.contains("direct=1"));
        assertTrue(summary.contains("MAIN_SAMPLED=1"));
        assertTrue(summary.contains("COOLDOWN=1"));
        assertTrue(summary.contains("firstMainSampled=["));
    }
}
