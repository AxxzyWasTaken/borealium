package org.aurora.borealium.vk2;

import org.aurora.borealium.vk2.DirectSwapchainPolicy.Fallback;
import org.aurora.borealium.vk2.DirectSwapchainPolicy.FrameState;
import org.aurora.borealium.vk2.DirectSwapchainPolicy.ScreenBlurGate;
import org.junit.jupiter.api.Test;

import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

final class DirectSwapchainPolicyTest {
    static FrameState allClear() {
        FrameState s = new FrameState();
        s.configured = true;
        s.runtimeEnabled = true;
        s.fastPathsAvailable = true;
        s.vulkanSurface = true;
        s.swapchainUsageSupported = true;
        s.surfaceReady = true;
        s.sizesMatch = true;
        s.mainIsRgba8 = true;
        return s;
    }

    @Test
    void unsetPropertyMeansMode2Only() {
        for (String unset : new String[] {null, "", "  "}) {
            assertTrue(DirectSwapchainPolicy.isConfigured(unset, true, true), "Mode 2");
            assertFalse(DirectSwapchainPolicy.isConfigured(unset, true, false), "Mode 1");
            assertFalse(DirectSwapchainPolicy.isConfigured(unset, false, false), "without Polydium");
        }
    }

    @Test
    void explicitPropertyOverridesTheDefault() {
        assertTrue(DirectSwapchainPolicy.isConfigured("true", true, true));
        assertTrue(DirectSwapchainPolicy.isConfigured(" TRUE ", false, false));
        assertFalse(DirectSwapchainPolicy.isConfigured("false", true, true));
        assertFalse(DirectSwapchainPolicy.isConfigured("false", false, false));
        assertFalse(DirectSwapchainPolicy.isConfigured("yes", true, true), "typos must not enable it");
    }

    @Test
    void mode1NeverRunsIt() {
        // The encoder and render-pass mixins are not applied in Mode 1.
        assertFalse(DirectSwapchainPolicy.isConfigured("true", true, false));
    }

    @Test
    void aFrameWithoutBlockersRendersDirectly() {
        assertEquals(Fallback.NONE, DirectSwapchainPolicy.evaluate(allClear()));
    }

    @Test
    void everyBlockerAloneSendsTheFrameOffscreen() {
        Map<Fallback, Consumer<FrameState>> blockers = new LinkedHashMap<>();
        blockers.put(Fallback.DISABLED, s -> s.configured = false);
        blockers.put(Fallback.RUNTIME_OFF, s -> s.runtimeEnabled = false);
        blockers.put(Fallback.INCOMPATIBLE, s -> s.incompatible = true);
        blockers.put(Fallback.COOLDOWN, s -> s.coolingDown = true);
        blockers.put(Fallback.FAST_PATHS_OFF, s -> s.fastPathsAvailable = false);
        blockers.put(Fallback.NOT_VULKAN_SURFACE, s -> s.vulkanSurface = false);
        blockers.put(Fallback.SWAPCHAIN_USAGE, s -> s.swapchainUsageSupported = false);
        blockers.put(Fallback.SURFACE_NOT_READY, s -> s.surfaceReady = false);
        blockers.put(Fallback.SIZE_MISMATCH, s -> s.sizesMatch = false);
        blockers.put(Fallback.MAIN_TARGET_FORMAT, s -> s.mainIsRgba8 = false);
        blockers.put(Fallback.IRIS_SHADERS, s -> s.irisShaders = true);
        blockers.put(Fallback.INCOMPATIBLE_MOD, s -> s.incompatibleMod = true);
        blockers.put(Fallback.IMPROVED_TRANSPARENCY, s -> s.improvedTransparency = true);
        blockers.put(Fallback.POST_EFFECT, s -> s.postEffect = true);
        blockers.put(Fallback.MENU_BLUR, s -> s.menuBlur = true);
        blockers.put(Fallback.SCREENSHOT, s -> s.screenshotPending = true);
        blockers.put(Fallback.FRAME_CAPTURE, s -> s.frameCapture = true);
        blockers.put(Fallback.GPU_DRIVEN, s -> s.gpuDriven = true);
        blockers.forEach((expected, block) -> {
            FrameState s = allClear();
            block.accept(s);
            assertEquals(expected, DirectSwapchainPolicy.evaluate(s));
        });
        // One blocker per input field, so a new field cannot be forgotten here.
        assertEquals(FrameState.class.getFields().length, blockers.size());
    }

    private static Fallback frameWithBlurMod(ScreenBlurGate gate, boolean screenOpen, long now) {
        FrameState s = allClear();
        s.incompatibleMod = !DirectSwapchainPolicy.findIncompatibleMods(Set.of("blur", "polyblur")::contains).isEmpty();
        s.menuBlur = gate.update(true, screenOpen, now);
        return DirectSwapchainPolicy.evaluate(s);
    }

    @Test
    void blurModsOnlyBlockWhileAScreenIsOpenOrFadingOut() {
        ScreenBlurGate gate = new ScreenBlurGate();
        long grace = ScreenBlurGate.CLOSE_GRACE_NANOS;
        long open = Long.MAX_VALUE - 5; // nanoTime() may overflow
        assertEquals(Fallback.NONE, frameWithBlurMod(gate, false, open - 10), "in world, no screen yet");
        assertEquals(Fallback.MENU_BLUR, frameWithBlurMod(gate, true, open), "screen open");
        assertEquals(Fallback.MENU_BLUR, frameWithBlurMod(gate, false, open + 1), "fade starts");
        assertEquals(Fallback.MENU_BLUR, frameWithBlurMod(gate, false, open + grace - 1), "fade ends");
        assertEquals(Fallback.NONE, frameWithBlurMod(gate, false, open + grace), "back in world");
        assertEquals(Fallback.MENU_BLUR, frameWithBlurMod(gate, true, open + grace * 2), "reopened");
    }

    @Test
    void screensDoNotBlockWithoutABlurMod() {
        ScreenBlurGate gate = new ScreenBlurGate();
        assertFalse(gate.update(false, true, 0L));
        assertFalse(gate.update(false, false, 1L));
    }

    @Test
    void incompatibleModsAreReportedById() {
        assertEquals(List.of(), DirectSwapchainPolicy.findIncompatibleMods(Set.of("blur", "polyblur", "sodium")::contains));
        assertEquals(List.of("sgvulkanite", "voxy"),
                DirectSwapchainPolicy.findIncompatibleMods(Set.of("voxy", "sgvulkanite", "blur")::contains));
    }

    @Test
    void everyFallbackHasADistinctDescription() {
        long distinct = EnumSet.allOf(Fallback.class).stream().map(Fallback::description).distinct().count();
        assertEquals(Fallback.values().length, distinct);
    }

    @Test
    void readAwareBlurGateResumesFastForUnblurredScreens() {
        ScreenBlurGate gate = new ScreenBlurGate();
        long t = 1_000_000_000L;
        assertFalse(gate.update(true, false, false, t));
        // Screen opens (e.g. ChatScreen) and never samples mainColor.
        assertTrue(gate.update(true, true, false, t + 1_000_000L));
        assertTrue(gate.update(true, true, false, t + 2_000_000L));
        long closeTime = t + 2_000_000L;
        // Still within 50 ms grace
        assertTrue(gate.update(true, false, false, closeTime + 10_000_000L));
        assertTrue(gate.update(true, false, false, closeTime + 20_000_000L));
        assertTrue(gate.update(true, false, false, closeTime + 30_000_000L));
        // After 50 ms + >=4 quiet frames -> resumes direct without waiting 1 full second!
        assertFalse(gate.update(true, false, false, closeTime + ScreenBlurGate.UNBLURRED_CLOSE_GRACE_NANOS));
    }

    @Test
    void readAwareBlurGateCoversSlowBlurFadePastOneSecond() {
        ScreenBlurGate gate = new ScreenBlurGate();
        long t = 5_000_000_000L;
        assertTrue(gate.update(true, true, true, t));
        // Screen closes, but blur fade keeps reading mainColor for 1.5 seconds (> CLOSE_GRACE_NANOS)
        for (int i = 1; i <= 15; i++) {
            assertTrue(gate.update(true, false, true, t + i * 100_000_000L),
                    "must stay offscreen while fade is still sampling mainColor");
        }
        long lastRead = t + 1_500_000_000L;
        // Reads stop: stays offscreen for QUIET_AFTER_READ_NANOS + QUIET_AFTER_READ_FRAMES
        assertTrue(gate.update(true, false, false, lastRead + 30_000_000L));
        assertTrue(gate.update(true, false, false, lastRead + 60_000_000L));
        assertTrue(gate.update(true, false, false, lastRead + 90_000_000L));
        assertFalse(gate.update(true, false, false, lastRead + ScreenBlurGate.QUIET_AFTER_READ_NANOS));
    }

    @Test
    void postRenderBlurMismatchAndWorldJoinSettleProtectAgainstMainSampled() {
        ScreenBlurGate gate = new ScreenBlurGate();
        long t = 2_000_000_000L;

        // 1. Steady state: needsTimestamp is false (zero nanoTime overhead).
        assertFalse(gate.needsTimestamp(false, false));
        assertFalse(gate.needsTimestamp(true, false));

        // 2. Pre-render firstStratumAfterBlur timing bug: blur appeared DURING GameRenderer.render().
        gate.notePostRenderBlur(t);
        assertTrue(gate.needsTimestamp(false, false));
        assertTrue(gate.updateSettleAndPostRenderBlur(true, false, t + 10_000_000L),
                "Next frame must stay offscreen while post-render blur reads mainColor");
        long lastRead = t + 10_000_000L;
        // Once reads stop, recovers cleanly after QUIET_AFTER_READ_FRAMES + QUIET_AFTER_READ_NANOS.
        assertTrue(gate.updateSettleAndPostRenderBlur(false, false, lastRead + 30_000_000L));
        assertTrue(gate.updateSettleAndPostRenderBlur(false, false, lastRead + 60_000_000L));
        assertTrue(gate.updateSettleAndPostRenderBlur(false, false, lastRead + 90_000_000L));
        assertFalse(gate.updateSettleAndPostRenderBlur(
                false, false, lastRead + ScreenBlurGate.QUIET_AFTER_READ_NANOS));
        assertFalse(gate.needsTimestamp(false, false), "Steady state skips nanoTime again after recovery");

        // 3. World-join settle window holds offscreen for WORLD_JOIN_SETTLE_NANOS (250 ms)
        //    and extends seamlessly if a join fade reads mainColor mid-settle.
        long joinTime = 10_000_000_000L;
        gate.noteWorldJoin(joinTime);
        assertTrue(gate.needsTimestamp(false, false));
        assertTrue(gate.updateSettleAndPostRenderBlur(false, false, joinTime + 100_000_000L));
        // Fade reads mainColor at +150ms -> hands off to quiet-after-read gate
        long fadeRead = joinTime + 150_000_000L;
        assertTrue(gate.updateSettleAndPostRenderBlur(true, false, fadeRead));
        assertTrue(gate.updateSettleAndPostRenderBlur(false, false, fadeRead + 30_000_000L));
        assertTrue(gate.updateSettleAndPostRenderBlur(false, false, fadeRead + 60_000_000L));
        assertTrue(gate.updateSettleAndPostRenderBlur(false, false, fadeRead + 90_000_000L));
        assertFalse(gate.updateSettleAndPostRenderBlur(
                false, false, fadeRead + ScreenBlurGate.QUIET_AFTER_READ_NANOS));
        assertFalse(gate.needsTimestamp(false, false));

        // 4. Clean world join with zero reads finishes right at WORLD_JOIN_SETTLE_NANOS.
        long join2 = 20_000_000_000L;
        gate.noteWorldJoin(join2);
        assertTrue(gate.updateSettleAndPostRenderBlur(false, false, join2 + ScreenBlurGate.WORLD_JOIN_SETTLE_NANOS - 1L));
        assertFalse(gate.updateSettleAndPostRenderBlur(false, false, join2 + ScreenBlurGate.WORLD_JOIN_SETTLE_NANOS));
    }
}
