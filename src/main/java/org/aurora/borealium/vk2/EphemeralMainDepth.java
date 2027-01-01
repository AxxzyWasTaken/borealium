package org.aurora.borealium.vk2;

import org.aurora.borealium.compat.ModCompatMatrix;
import org.aurora.borealium.compat.PolydiumCoexistPolicy;
import org.aurora.borealium.vk2.EphemeralMainDepthPolicy.FrameState;
import org.aurora.borealium.vk2.EphemeralMainDepthPolicy.SkipReason;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;

/**
 * Render-thread state machine for ephemeral {@code mainDepth}
 * ({@code VK_ATTACHMENT_STORE_OP_DONT_CARE}) on non-capture world frames.
 *
 * <p>Lifecycle per frame:
 * <ol>
 *   <li>{@link #beginFrame} records the frame-level gates and resets per-frame state.</li>
 *   <li>{@link #armForLevelFrame} runs at {@code LevelRenderer.addMainPass()} HEAD (after
 *       Polydium's {@code OcclusionCuller} has set {@code OcclusionDepth.captureDue} and after
 *       {@code OitFramePlan} has been computed, but before {@code FrameGraphBuilder.execute()}
 *       opens any GPU render pass).</li>
 *   <li>{@code VulkanCommandEncoderVk2Mixin} queries {@link #shouldDiscardDepthOnPassStart} when
 *       opening a full-coverage dynamic render pass on {@code mainDepth}, keeps the pass
 *       suspended across {@code sky -> main -> hand -> GUI}, and marks {@code mainDepth}
 *       discarded when the hardware pass closes.</li>
 *   <li>Safety latch: if ANY unexpected consumer reads {@code mainDepth} after an ephemeral pass
 *       opened/closed, or if a mid-frame split occurs after world depth was written and a later
 *       pass tries to {@code LOAD_OP_LOAD} discarded depth, {@link #reportUnexpectedDepthConsumer}
 *       latches {@code depthReadFallback} permanently for the session, logs once, and forces
 *       {@code STORE_OP_STORE} on all subsequent frames.</li>
 * </ol>
 */
public final class EphemeralMainDepth {
    private static final Logger LOGGER = LoggerFactory.getLogger("borealium-vk2");

    private static Boolean configured;
    private static Boolean configuredOverrideForTesting;

    private static final FrameState STATE = new FrameState();

    private static long mainDepthImage;
    private static boolean armed;
    private static boolean ephemeralPassOpen;
    private static boolean ephemeralUsedThisFrame;
    private static boolean mainDepthDiscardedThisFrame;

    /**
     * True between {@code addMainPass()} and {@code executeSolid()} HEAD: while only the sky pass
     * (all {@code depthWrite=false}) has touched {@code mainDepth}, a split caused by
     * {@code prepareTranslucents()} buffer uploads can safely promote {@code main}'s depth
     * {@code LOAD_OP_LOAD} to {@code LOAD_OP_CLEAR(skyClearDepthValue)}.
     */
    private static boolean beforeMainWorldDepthWrite;
    private static boolean skyClearedDepth;
    private static double skyClearDepthValue;

    private static boolean depthReadFallback;
    private static String fallbackReason;
    private static boolean loggedActive;

    private static long framesTotal;
    private static long framesEphemeral;
    private static SkipReason lastSkipReason = SkipReason.DISABLED;

    private EphemeralMainDepth() {
    }

    // ---------------------------------------------------------------- configuration

    public static boolean isConfigured() {
        Boolean override = configuredOverrideForTesting;
        if (override != null) {
            return override;
        }
        Boolean value = configured;
        if (value == null) {
            value = EphemeralMainDepthPolicy.isConfigured(
                    System.getProperty(EphemeralMainDepthPolicy.SYSPROP),
                    ModCompatMatrix.hasPolydiumSafe(),
                    PolydiumCoexistPolicy.isVulkanTakeoverActive(PolydiumCoexistPolicy::isModLoadedSafe));
            configured = value;
        }
        return value;
    }

    // ---------------------------------------------------------------- frame lifecycle

    /**
     * Called once per frame right before {@code GameRenderer.render()}.
     */
    public static void beginFrame(
            long depthImage,
            boolean fastPathsAvailable,
            boolean irisShaders,
            boolean incompatibleMod,
            boolean gpuDriven,
            boolean renderingLevel,
            boolean screenshotOrCapture,
            boolean menuBlur) {
        mainDepthImage = depthImage;
        armed = false;
        ephemeralPassOpen = false;
        ephemeralUsedThisFrame = false;
        mainDepthDiscardedThisFrame = false;
        beforeMainWorldDepthWrite = false;
        skyClearedDepth = false;
        skyClearDepthValue = 0.0;

        FrameState s = STATE;
        s.configured = isConfigured();
        s.runtimeEnabled = VulkanFastPathConfig.isEphemeralDepthStoreDontCareEnabled();
        s.fallbackLatched = depthReadFallback;
        s.fastPathsAvailable = fastPathsAvailable;
        s.irisShaders = irisShaders;
        s.incompatibleMod = incompatibleMod;
        s.gpuDriven = gpuDriven;
        s.renderingLevel = renderingLevel;
        s.hasMainDepth = depthImage != 0L;
        s.screenshotOrCapture = screenshotOrCapture;
        s.menuBlur = menuBlur;
        // Conservative defaults until armForLevelFrame() refines them for a world frame.
        s.oitTargetsNeeded = true;
        s.postEffectReadsMainDepth = true;
        s.alwaysOnTopDepth = true;
        s.occlusionCaptureDue = true;

        if (!s.configured) {
            lastSkipReason = SkipReason.DISABLED;
            return;
        }
        framesTotal++;
        if (!renderingLevel) {
            lastSkipReason = EphemeralMainDepthPolicy.evaluate(s);
        }
    }

    /**
     * Called at {@code LevelRenderer.addMainPass()} HEAD, after {@code OcclusionCuller.cull()}
     * has computed {@code OcclusionDepth.captureDue} and after {@code OitFramePlan} is ready,
     * before {@code FrameGraphBuilder.execute()} opens any GPU render pass.
     */
    public static SkipReason armForLevelFrame(
            boolean oitTargetsNeeded,
            boolean postEffectReadsMainDepth,
            boolean alwaysOnTopDepth,
            boolean occlusionCaptureDue) {
        FrameState s = STATE;
        s.configured = isConfigured();
        s.runtimeEnabled = VulkanFastPathConfig.isEphemeralDepthStoreDontCareEnabled();
        s.fallbackLatched = depthReadFallback;
        s.oitTargetsNeeded = oitTargetsNeeded;
        s.postEffectReadsMainDepth = postEffectReadsMainDepth;
        s.alwaysOnTopDepth = alwaysOnTopDepth;
        s.occlusionCaptureDue = occlusionCaptureDue;

        SkipReason reason = EphemeralMainDepthPolicy.evaluate(s);
        lastSkipReason = reason;
        if (reason == SkipReason.NONE) {
            armed = true;
            beforeMainWorldDepthWrite = true;
        } else {
            armed = false;
            beforeMainWorldDepthWrite = false;
        }
        return reason;
    }

    /** Called at {@code LevelRenderer.executeSolid()} HEAD: world geometry is about to write depth. */
    public static void markMainWorldDepthWritten() {
        beforeMainWorldDepthWrite = false;
    }

    /** Called after {@code GameRenderer.render()} completes. */
    public static void endFrame() {
        armed = false;
        beforeMainWorldDepthWrite = false;
    }

    // ---------------------------------------------------------------- encoder hooks

    public static long mainDepthImage() {
        return mainDepthImage;
    }

    public static boolean isMainDepth(long vkImage) {
        return vkImage != 0L && vkImage == mainDepthImage;
    }

    public static boolean isArmed() {
        return armed && !depthReadFallback;
    }

    public static boolean wasMainDepthDiscardedThisFrame() {
        return mainDepthDiscardedThisFrame;
    }

    /**
     * Returns {@code true} if the hardware render pass opening on {@code depthImage} should apply
     * {@code VK_ATTACHMENT_STORE_OP_DONT_CARE}.
     */
    public static boolean shouldDiscardDepthOnPassStart(
            long depthImage, boolean fullCoverage, boolean clearingOrDiscarding) {
        if (!armed || depthReadFallback || !fullCoverage) {
            return false;
        }
        if (depthImage == 0L || depthImage != mainDepthImage) {
            return false;
        }
        if (mainDepthDiscardedThisFrame && !clearingOrDiscarding) {
            return false;
        }
        return true;
    }

    /**
     * If {@code sky} (all {@code depthWrite=false}) cleared {@code mainDepth} to a known value and
     * closed with {@code STORE_OP_DONT_CARE} before {@code executeSolid()} started (e.g. because
     * {@code prepareTranslucents()} uploaded a buffer), the immediately following {@code main}
     * pass's {@code LOAD_OP_LOAD} can be promoted cleanly to {@code LOAD_OP_CLEAR(clearValue)}.
     */
    public static boolean canPromoteSkySplitLoadToClear(long depthImage) {
        return armed
                && !depthReadFallback
                && depthImage != 0L
                && depthImage == mainDepthImage
                && mainDepthDiscardedThisFrame
                && beforeMainWorldDepthWrite
                && skyClearedDepth;
    }

    public static double skyClearDepthValue() {
        return skyClearDepthValue;
    }

    public static void onEphemeralPassStarted(long depthImage, boolean wasClear, double clearValue) {
        if (depthImage == 0L || depthImage != mainDepthImage) {
            return;
        }
        ephemeralPassOpen = true;
        if (!ephemeralUsedThisFrame) {
            ephemeralUsedThisFrame = true;
            framesEphemeral++;
            if (!loggedActive) {
                loggedActive = true;
                LOGGER.info("[borealium-vk2] Ephemeral mainDepth: ACTIVE (STORE_OP_DONT_CARE on non-capture frames)");
            }
        }
        if (wasClear && beforeMainWorldDepthWrite) {
            skyClearedDepth = true;
            skyClearDepthValue = clearValue;
        }
        if (VulkanFastPathConfig.statsEnabled) {
            VulkanFastPathConfig.STAT_EPHEMERAL_STORE_DONT_CARE.incrementAndGet();
        }
    }

    public static void onMainDepthPassEndedDiscarded(long depthImage) {
        if (depthImage != 0L && depthImage == mainDepthImage) {
            ephemeralPassOpen = false;
            mainDepthDiscardedThisFrame = true;
        }
    }

    public static void onMainDepthPassEndedStored(long depthImage) {
        if (depthImage != 0L && depthImage == mainDepthImage) {
            ephemeralPassOpen = false;
        }
    }

    // ---------------------------------------------------------------- safety latch

    /**
     * Called whenever a new pass opens on {@code depthImage} with {@code LOAD_OP_LOAD} (not clear,
     * not {@code LOAD_OP_DONT_CARE}, and not a sky-only pre-solid split).
     */
    public static void checkResumedDepthLoad(long depthImage) {
        if (depthImage != 0L && depthImage == mainDepthImage && mainDepthDiscardedThisFrame) {
            reportUnexpectedDepthConsumer("resumed mainDepth LOAD_OP_LOAD after STORE_OP_DONT_CARE");
        }
    }

    /**
     * Called on any shader sampled read or transfer read of a texture.
     */
    public static void checkDepthRead(long vkImage, String source) {
        if (vkImage != 0L
                && vkImage == mainDepthImage
                && (ephemeralPassOpen || mainDepthDiscardedThisFrame || ephemeralUsedThisFrame)) {
            reportUnexpectedDepthConsumer(source);
        }
    }

    /**
     * Called on entry to Polydium's {@code OcclusionDepth.capture()}.
     */
    public static void onOcclusionCaptureEntered() {
        if (ephemeralPassOpen || mainDepthDiscardedThisFrame || ephemeralUsedThisFrame || armed) {
            reportUnexpectedDepthConsumer("Polydium OcclusionDepth.capture ran on ephemeral frame");
        }
    }

    /**
     * Called if an active {@code STORE_OP_DONT_CARE} pass on {@code mainDepth} has to be split
     * mid-pass (e.g. for an unexpected dirty sampled image).
     */
    public static void onMidPassSplitDuringEphemeralPass(long depthImage) {
        if (depthImage != 0L && depthImage == mainDepthImage) {
            reportUnexpectedDepthConsumer("mid-pass split during ephemeral mainDepth pass");
        }
    }

    public static void reportUnexpectedDepthConsumer(String reason) {
        armed = false;
        beforeMainWorldDepthWrite = false;
        lastSkipReason = SkipReason.FALLBACK_LATCHED;
        if (!depthReadFallback) {
            depthReadFallback = true;
            fallbackReason = reason;
            LOGGER.warn(
                    "[borealium-vk2] Ephemeral mainDepth: safety fallback to STORE_OP_STORE ({})",
                    reason);
        }
    }

    // ---------------------------------------------------------------- diagnostics

    public static boolean isFallbackLatched() {
        return depthReadFallback;
    }

    public static String fallbackReason() {
        return fallbackReason;
    }

    public static SkipReason lastSkipReason() {
        return lastSkipReason;
    }

    public static long framesTotal() {
        return framesTotal;
    }

    public static long framesEphemeral() {
        return framesEphemeral;
    }

    /** {@code ephemeralDepth=ON (N/M frames)}, or fallback/store/off status. */
    public static String statusText() {
        if (!isConfigured()) {
            return "ephemeralDepth=off";
        }
        String frames = String.format(Locale.ROOT, "%d/%d frames", framesEphemeral, framesTotal);
        if (depthReadFallback) {
            return "ephemeralDepth=fallback (" + frames + ", " + fallbackReason + ")";
        }
        if (lastSkipReason == SkipReason.NONE) {
            return "ephemeralDepth=ON (" + frames + ")";
        }
        return "ephemeralDepth=store (" + frames + ", " + lastSkipReason.description() + ")";
    }

    static void setConfiguredForTesting(Boolean value) {
        configuredOverrideForTesting = value;
    }

    static void resetForTesting() {
        configuredOverrideForTesting = null;
        configured = null;
        mainDepthImage = 0L;
        armed = false;
        ephemeralPassOpen = false;
        ephemeralUsedThisFrame = false;
        mainDepthDiscardedThisFrame = false;
        beforeMainWorldDepthWrite = false;
        skyClearedDepth = false;
        skyClearDepthValue = 0.0;
        depthReadFallback = false;
        fallbackReason = null;
        loggedActive = false;
        framesTotal = 0L;
        framesEphemeral = 0L;
        lastSkipReason = SkipReason.DISABLED;
    }
}
