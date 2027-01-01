package org.aurora.borealium.vk2;

import org.aurora.borealium.vk2.EphemeralMainDepthPolicy.FrameState;
import org.aurora.borealium.vk2.EphemeralMainDepthPolicy.SkipReason;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

final class EphemeralMainDepthTest {
    private static final long MAIN_DEPTH = 0xD001L;
    private static final long OTHER_DEPTH = 0xD002L;

    @BeforeEach
    @AfterEach
    void reset() {
        VulkanFastPathConfig.resetDefaults();
        VulkanFastPathConfig.resetStats();
        EphemeralMainDepth.resetForTesting();
        PolydiumOcclusionDepthProbe.resetForTesting();
        EphemeralMainDepth.setConfiguredForTesting(true);
    }

    private static FrameState allClear() {
        FrameState s = new FrameState();
        s.configured = true;
        s.runtimeEnabled = true;
        s.fastPathsAvailable = true;
        s.renderingLevel = true;
        s.hasMainDepth = true;
        return s;
    }

    private static SkipReason beginWorldFrame(
            boolean oitTargetsNeeded,
            boolean postEffectReadsMainDepth,
            boolean alwaysOnTopDepth,
            boolean occlusionCaptureDue) {
        EphemeralMainDepth.beginFrame(
                MAIN_DEPTH,
                true,
                false,
                false,
                false,
                true,
                false,
                false);
        return EphemeralMainDepth.armForLevelFrame(
                oitTargetsNeeded,
                postEffectReadsMainDepth,
                alwaysOnTopDepth,
                occlusionCaptureDue);
    }

    @Test
    void unsetPropertyDefaultsToMode2Only() {
        for (String unset : new String[] {null, "", "  "}) {
            assertTrue(EphemeralMainDepthPolicy.isConfigured(unset, true, true), "Mode 2");
            assertFalse(EphemeralMainDepthPolicy.isConfigured(unset, true, false), "Mode 1");
            assertFalse(EphemeralMainDepthPolicy.isConfigured(unset, false, false), "without Polydium");
        }
    }

    @Test
    void explicitPropertyOverridesDefaultAndNeverEnablesMode1() {
        assertTrue(EphemeralMainDepthPolicy.isConfigured("true", true, true));
        assertTrue(EphemeralMainDepthPolicy.isConfigured(" TRUE ", false, false));
        assertFalse(EphemeralMainDepthPolicy.isConfigured("true", true, false), "Mode 1 never enables");
        assertFalse(EphemeralMainDepthPolicy.isConfigured("false", true, true));
        assertFalse(EphemeralMainDepthPolicy.isConfigured("false", false, false));
        assertFalse(EphemeralMainDepthPolicy.isConfigured("yes", true, true));
    }

    @Test
    void everyBlockerAloneKeepsStoreOpStore() {
        Map<SkipReason, Consumer<FrameState>> blockers = new LinkedHashMap<>();
        blockers.put(SkipReason.DISABLED, s -> s.configured = false);
        blockers.put(SkipReason.RUNTIME_OFF, s -> s.runtimeEnabled = false);
        blockers.put(SkipReason.FALLBACK_LATCHED, s -> s.fallbackLatched = true);
        blockers.put(SkipReason.FAST_PATHS_OFF, s -> s.fastPathsAvailable = false);
        blockers.put(SkipReason.IRIS_SHADERS, s -> s.irisShaders = true);
        blockers.put(SkipReason.INCOMPATIBLE_MOD, s -> s.incompatibleMod = true);
        blockers.put(SkipReason.GPU_DRIVEN, s -> s.gpuDriven = true);
        blockers.put(SkipReason.NO_WORLD_RENDER, s -> s.renderingLevel = false);
        blockers.put(SkipReason.MAIN_DEPTH_MISSING, s -> s.hasMainDepth = false);
        blockers.put(SkipReason.OIT_TARGETS_NEEDED, s -> s.oitTargetsNeeded = true);
        blockers.put(SkipReason.POST_EFFECT_DEPTH, s -> s.postEffectReadsMainDepth = true);
        blockers.put(SkipReason.ALWAYS_ON_TOP_DEPTH, s -> s.alwaysOnTopDepth = true);
        blockers.put(SkipReason.OCCLUSION_CAPTURE, s -> s.occlusionCaptureDue = true);
        blockers.put(SkipReason.SCREENSHOT_OR_CAPTURE, s -> s.screenshotOrCapture = true);
        blockers.put(SkipReason.MENU_BLUR, s -> s.menuBlur = true);

        blockers.forEach((expected, block) -> {
            FrameState s = allClear();
            block.accept(s);
            assertEquals(expected, EphemeralMainDepthPolicy.evaluate(s));
        });
        assertEquals(FrameState.class.getFields().length, blockers.size());
    }

    @Test
    void everySkipReasonHasDistinctDescription() {
        long distinct = EnumSet.allOf(SkipReason.class).stream()
                .map(SkipReason::description)
                .distinct()
                .count();
        assertEquals(SkipReason.values().length, distinct);
    }

    @Test
    void nonCaptureWorldFrameUsesStoreOpDontCareAndReportsStatus() {
        assertEquals(SkipReason.NONE, beginWorldFrame(false, false, false, false));
        assertTrue(EphemeralMainDepth.isArmed());
        assertTrue(EphemeralMainDepth.shouldDiscardDepthOnPassStart(MAIN_DEPTH, true, true));
        assertFalse(EphemeralMainDepth.shouldDiscardDepthOnPassStart(MAIN_DEPTH, false, true),
                "partial coverage must keep STORE_OP_STORE");
        assertFalse(EphemeralMainDepth.shouldDiscardDepthOnPassStart(OTHER_DEPTH, true, true),
                "non-main depth untouched");

        EphemeralMainDepth.onEphemeralPassStarted(MAIN_DEPTH, true, 0.0);
        EphemeralMainDepth.markMainWorldDepthWritten();
        EphemeralMainDepth.onMainDepthPassEndedDiscarded(MAIN_DEPTH);
        EphemeralMainDepth.endFrame();

        assertEquals(1L, EphemeralMainDepth.framesTotal());
        assertEquals(1L, EphemeralMainDepth.framesEphemeral());
        assertEquals("ephemeralDepth=ON (1/1 frames)", EphemeralMainDepth.statusText());
        assertFalse(EphemeralMainDepth.isFallbackLatched());
    }

    @Test
    void occlusionCaptureFrameKeepsStoreOpStoreWithoutLatchingFallback() {
        assertEquals(SkipReason.OCCLUSION_CAPTURE, beginWorldFrame(false, false, false, true));
        assertFalse(EphemeralMainDepth.isArmed());
        assertFalse(EphemeralMainDepth.shouldDiscardDepthOnPassStart(MAIN_DEPTH, true, true));

        // Capture runs cleanly on a predicted capture frame -> must NOT trip fallback!
        EphemeralMainDepth.onOcclusionCaptureEntered();
        EphemeralMainDepth.checkDepthRead(MAIN_DEPTH, "shader sampled mainDepth");
        EphemeralMainDepth.endFrame();

        assertFalse(EphemeralMainDepth.isFallbackLatched());
        assertEquals(0L, EphemeralMainDepth.framesEphemeral());
        assertEquals(1L, EphemeralMainDepth.framesTotal());
        assertTrue(EphemeralMainDepth.statusText().startsWith("ephemeralDepth=store (0/1 frames, "));

        // Next non-capture frame resumes ephemeral STORE_OP_DONT_CARE immediately.
        assertEquals(SkipReason.NONE, beginWorldFrame(false, false, false, false));
        assertTrue(EphemeralMainDepth.shouldDiscardDepthOnPassStart(MAIN_DEPTH, true, true));
        EphemeralMainDepth.onEphemeralPassStarted(MAIN_DEPTH, true, 0.0);
        EphemeralMainDepth.onMainDepthPassEndedDiscarded(MAIN_DEPTH);
        EphemeralMainDepth.endFrame();
        assertEquals("ephemeralDepth=ON (1/2 frames)", EphemeralMainDepth.statusText());
    }

    @Test
    void skySplitBeforeSolidPromotesMainLoadToClearWithoutFallback() {
        assertEquals(SkipReason.NONE, beginWorldFrame(false, false, false, false));
        assertTrue(EphemeralMainDepth.shouldDiscardDepthOnPassStart(MAIN_DEPTH, true, true));
        EphemeralMainDepth.onEphemeralPassStarted(MAIN_DEPTH, true, 0.0);
        // prepareTranslucents() splits sky pass before executeSolid() runs
        EphemeralMainDepth.onMainDepthPassEndedDiscarded(MAIN_DEPTH);

        assertTrue(EphemeralMainDepth.canPromoteSkySplitLoadToClear(MAIN_DEPTH));
        assertEquals(0.0, EphemeralMainDepth.skyClearDepthValue());
        // Main pass promotes LOAD_OP_LOAD -> LOAD_OP_CLEAR(0.0) and stays ephemeral
        assertTrue(EphemeralMainDepth.shouldDiscardDepthOnPassStart(MAIN_DEPTH, true, true));
        EphemeralMainDepth.onEphemeralPassStarted(MAIN_DEPTH, true, 0.0);
        EphemeralMainDepth.markMainWorldDepthWritten();
        assertFalse(EphemeralMainDepth.canPromoteSkySplitLoadToClear(MAIN_DEPTH));
        EphemeralMainDepth.onMainDepthPassEndedDiscarded(MAIN_DEPTH);
        EphemeralMainDepth.endFrame();

        assertFalse(EphemeralMainDepth.isFallbackLatched());
        assertEquals(1L, EphemeralMainDepth.framesEphemeral(), "counted once per frame");
    }

    @Test
    void resumedLoadAfterSolidDiscardTripsSafetyFallback() {
        assertEquals(SkipReason.NONE, beginWorldFrame(false, false, false, false));
        EphemeralMainDepth.onEphemeralPassStarted(MAIN_DEPTH, true, 0.0);
        EphemeralMainDepth.markMainWorldDepthWritten();
        EphemeralMainDepth.onMainDepthPassEndedDiscarded(MAIN_DEPTH);

        // A later pass with explicit clear (e.g. render3dHud or GUI) is safe
        assertTrue(EphemeralMainDepth.shouldDiscardDepthOnPassStart(MAIN_DEPTH, true, true));
        // A later pass trying LOAD_OP_LOAD on discarded mainDepth must NOT discard and must trip fallback
        assertFalse(EphemeralMainDepth.shouldDiscardDepthOnPassStart(MAIN_DEPTH, true, false));
        EphemeralMainDepth.checkResumedDepthLoad(MAIN_DEPTH);

        assertTrue(EphemeralMainDepth.isFallbackLatched());
        assertFalse(EphemeralMainDepth.isArmed());
        assertTrue(EphemeralMainDepth.statusText().startsWith("ephemeralDepth=fallback (1/1 frames, "));

        // Subsequent frames stay on STORE_OP_STORE
        assertEquals(SkipReason.FALLBACK_LATCHED, beginWorldFrame(false, false, false, false));
        assertFalse(EphemeralMainDepth.shouldDiscardDepthOnPassStart(MAIN_DEPTH, true, true));
    }

    @Test
    void unexpectedShaderOrTransferDepthReadTripsSafetyFallback() {
        assertEquals(SkipReason.NONE, beginWorldFrame(false, false, false, false));
        EphemeralMainDepth.onEphemeralPassStarted(MAIN_DEPTH, true, 0.0);
        EphemeralMainDepth.checkDepthRead(OTHER_DEPTH, "shader sampled other depth");
        assertFalse(EphemeralMainDepth.isFallbackLatched(), "reads of other textures are ignored");

        EphemeralMainDepth.checkDepthRead(MAIN_DEPTH, "shader sampled mainDepth");
        assertTrue(EphemeralMainDepth.isFallbackLatched());
        assertEquals("shader sampled mainDepth", EphemeralMainDepth.fallbackReason());
        assertEquals(SkipReason.FALLBACK_LATCHED, beginWorldFrame(false, false, false, false));
    }

    @Test
    void unpredictedOcclusionCaptureTripsSafetyFallback() {
        assertEquals(SkipReason.NONE, beginWorldFrame(false, false, false, false));
        EphemeralMainDepth.onEphemeralPassStarted(MAIN_DEPTH, true, 0.0);
        EphemeralMainDepth.onOcclusionCaptureEntered();
        assertTrue(EphemeralMainDepth.isFallbackLatched());
        assertEquals(SkipReason.FALLBACK_LATCHED, beginWorldFrame(false, false, false, false));
    }

    @Test
    void midPassSplitDuringEphemeralPassTripsSafetyFallback() {
        assertEquals(SkipReason.NONE, beginWorldFrame(false, false, false, false));
        EphemeralMainDepth.onEphemeralPassStarted(MAIN_DEPTH, true, 0.0);
        EphemeralMainDepth.onMidPassSplitDuringEphemeralPass(MAIN_DEPTH);
        assertTrue(EphemeralMainDepth.isFallbackLatched());
    }

    @Test
    void disabledStatusTextWhenUnconfigured() {
        EphemeralMainDepth.setConfiguredForTesting(false);
        assertEquals("ephemeralDepth=off", EphemeralMainDepth.statusText());
    }

    @Test
    void renderPassCoalescerPreservesEphemeralDepthFlagsAcrossContinuation() {
        RenderPassCoalescer coalescer = new RenderPassCoalescer();
        long[] views = new long[] {0x10L};
        long[] images = new long[] {0x20L};
        coalescer.suspend(
                0xCB1L, views, images, 1, 0x30L, MAIN_DEPTH, true, true,
                0, 0, 1920, 1080, 1920, 1080, "sky");
        assertTrue(coalescer.hasSuspendedPass());
        assertTrue(coalescer.depthStoreDontCare());
        assertTrue(coalescer.depthStoreDontCareCoalesceable());

        assertTrue(coalescer.canContinue(
                0xCB1L, views, 1, false, 0x30L,
                0, 0, 1920, 1080, 1920, 1080, false, false));
        assertEquals("sky", coalescer.consumeContinuation());
        assertTrue(coalescer.depthStoreDontCare(), "continuation preserves open hardware pass storeOp");
        assertTrue(coalescer.depthStoreDontCareCoalesceable());

        coalescer.suspend(
                0xCB1L, views, images, 1, 0x30L, MAIN_DEPTH, true, true,
                0, 0, 1920, 1080, 1920, 1080, "main");
        assertTrue(coalescer.beginEndingSuspended());
        assertTrue(coalescer.depthStoreDontCare());
        coalescer.finishEndingSuspended();
        assertFalse(coalescer.depthStoreDontCare());
        assertFalse(coalescer.depthStoreDontCareCoalesceable());
    }
}
