package org.aurora.borealium.vk2;

import org.aurora.borealium.compat.ModCompatMatrix;
import org.aurora.borealium.compat.PolydiumCoexistPolicy;
import org.aurora.borealium.telemetry.BenchTelemetry;
import org.aurora.borealium.vk2.DirectSwapchainPolicy.Fallback;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.Locale;

/**
 * Render-thread state of direct-to-swapchain rendering.
 *
 * <p>A frame starts {@link Phase#ARMED} if the policy allows it. The first render pass whose only
 * color attachment is the main target switches it to {@link Phase#ACTIVE}: the swapchain image is
 * acquired and takes the place of the main color attachment until the present. Textures keep their
 * own handles; only attachments and clears are substituted, so a sampled or copied main target is
 * easy to recognize and is served from a copy.
 *
 * <p>Passes on the swapchain image are mirrored in Y ({@link DirectSwapchainFlip}). Color and depth
 * attachments share one viewport, so main depth is mirrored as well while a frame is active.
 */
public final class DirectSwapchain {
    public enum Phase { IDLE, ARMED, ACTIVE }

    private static final Logger LOGGER = LoggerFactory.getLogger("borealium-vk2");

    public static final int VK_FORMAT_R8G8B8A8_UNORM = 37;
    public static final int VK_FORMAT_B8G8R8A8_UNORM = 44;

    /** Offscreen frames after an unexpected access; doubles each time up to the maximum. */
    static final int COOLDOWN_FRAMES = 120;
    static final int MAX_COOLDOWN_FRAMES = 120 << 5;
    /** Consecutive clean direct frames required to reset {@link #nextCooldown} back to baseline. */
    static final int COOLDOWN_RESET_CLEAN_FRAMES = 240;
    /** Quiet offscreen frames required after observed main-color reads stop during cooldown. */
    static final int COOLDOWN_QUIET_FRAMES = 4;
    /**
     * Maximum consecutive frames cooldown may stay pinned at {@code COOLDOWN_QUIET_FRAMES - 1}
     * before issuing a single non-escalating recovery probe so an offscreen-only read cannot
     * permanently lock out direct-to-swapchain.
     */
    static final int PINNED_COOLDOWN_PROBE_FRAMES = 1800;
    /** Cap routine RESUMED info logs to avoid log noise during normal play. */
    private static final int MAX_RESUMED_LOGS = 5;

    private static Boolean configured;
    private static Boolean configuredOverrideForTesting;

    /** Format that pipeline variants are compiled for. Set when the window surface is created. */
    private static volatile int swapchainFormat = VK_FORMAT_B8G8R8A8_UNORM;

    private static volatile String incompatibleReason;
    private static volatile Object incompatibleOwner;

    private static Phase phase = Phase.IDLE;
    private static long mainColorImage;
    private static long mainDepthImage;
    private static long swapImage;
    private static long swapView;
    private static int width;
    private static int height;

    private static boolean passFlipped;
    private static boolean flippedDepthReadAllowed;
    private static boolean mainStale;

    /** This frame's image was acquired here, so later acquire/configure calls must be ignored. */
    private static boolean acquiredHere;
    private static boolean reconfigureSkipped;

    private static int cooldown;
    private static int nextCooldown = COOLDOWN_FRAMES;
    private static int cleanDirectStreak;
    private static boolean cooldownStartedThisFrame;
    private static boolean mainColorReadThisFrame;
    private static boolean mainColorReadLastFrame;
    private static int pinnedCooldownFrames;
    private static boolean probeActiveThisFrame;

    private static long framesTotal;
    private static long framesDirect;
    private static Fallback lastFallback = Fallback.DISABLED;
    private static boolean loggedActive;
    private static boolean wasOffscreenAfterActive;
    private static long offscreenStreak;
    private static Fallback offscreenStreakCause = Fallback.NONE;
    private static int resumedLogCount;
    private static final EnumSet<Fallback> LOGGED = EnumSet.noneOf(Fallback.class);

    // Bench telemetry state (only touched when BenchTelemetry.ENABLED or in unit-test helpers)
    private static final long[] FALLBACK_COUNTS = new long[Fallback.values().length];
    private static boolean loggedMainSampledCaller;
    private static String lastMainSampledCaller;
    private static long benchTelemetryLastLogFrame;

    private DirectSwapchain() {
    }

    // ---------------------------------------------------------------- configuration

    /** Startup decision: selects swapchain usage and whether pipeline variants get compiled. */
    public static boolean isConfigured() {
        Boolean override = configuredOverrideForTesting;
        if (override != null) {
            return override;
        }
        Boolean value = configured;
        if (value == null) {
            value = DirectSwapchainPolicy.isConfigured(
                    System.getProperty(DirectSwapchainPolicy.SYSPROP),
                    ModCompatMatrix.hasPolydiumSafe(),
                    PolydiumCoexistPolicy.isVulkanTakeoverActive(PolydiumCoexistPolicy::isModLoadedSafe));
            configured = value;
        }
        return value;
    }

    public static void publishSwapchainFormat(int format) {
        swapchainFormat = format;
    }

    public static int swapchainFormat() {
        return swapchainFormat;
    }

    /** Blocks the feature while {@code owner} (usually a pipeline) exists; {@code null} = for good. */
    public static void markIncompatible(Object owner, String reason) {
        if (incompatibleReason == null) {
            incompatibleOwner = owner;
            incompatibleReason = reason;
            LOGGER.info("[borealium-vk2] Direct-to-swapchain: offscreen fallback ({})", reason);
        }
    }

    /** A mirrored pass had to skip draws, because {@code pipeline} has no variant for it. */
    public static void onVariantMissing(Object pipeline) {
        if (!cooldownStartedThisFrame) {
            markIncompatible(pipeline, "a pipeline has no swapchain variant");
        }
    }

    public static void onPipelineDestroyed(Object pipeline) {
        if (incompatibleOwner != null && incompatibleOwner == pipeline) {
            incompatibleOwner = null;
            incompatibleReason = null;
        }
    }

    public static boolean isIncompatible() {
        return incompatibleReason != null;
    }

    // ---------------------------------------------------------------- frame lifecycle

    /** Starts a frame. {@code state} holds everything except the fields that this class owns. */
    public static Fallback beginFrame(
            DirectSwapchainPolicy.FrameState state, long mainColor, long mainDepth) {
        if (phase != Phase.IDLE) {
            // The previous frame was abandoned half-way (an exception unwound the render loop).
            endFrameState();
            startCooldown();
        }
        acquiredHere = false;
        passFlipped = false;
        flippedDepthReadAllowed = false;
        cooldownStartedThisFrame = false;

        boolean readPrevFrame = mainColorReadThisFrame;
        mainColorReadThisFrame = false;
        mainColorReadLastFrame = readPrevFrame;
        probeActiveThisFrame = false;
        if (mainColor != 0L) {
            if (mainColorImage != 0L && mainColorImage != mainColor) {
                // Main target was recreated (e.g. window resize): do not carry over a stale read
                // flag from the previous VkImage handle into cooldown pinning.
                readPrevFrame = false;
                mainColorReadLastFrame = false;
                pinnedCooldownFrames = 0;
            }
            mainColorImage = mainColor;
        }
        if (mainDepth != 0L) {
            mainDepthImage = mainDepth;
        }

        state.runtimeEnabled = VulkanFastPathConfig.isDirectSwapchainEnabled();
        state.incompatible = isIncompatible();
        boolean pinnedProbe = false;
        if (cooldown > 0) {
            if (readPrevFrame) {
                if (cooldown <= COOLDOWN_QUIET_FRAMES - 1) {
                    pinnedCooldownFrames++;
                    if (pinnedCooldownFrames >= PINNED_COOLDOWN_PROBE_FRAMES) {
                        // Issue a single non-escalating recovery probe so an offscreen-only read
                        // cannot permanently lock out direct-to-swapchain.
                        pinnedCooldownFrames = 0;
                        cooldown = 0;
                        pinnedProbe = true;
                    } else {
                        cooldown = COOLDOWN_QUIET_FRAMES - 1;
                    }
                } else {
                    cooldown = Math.max(cooldown - 1, COOLDOWN_QUIET_FRAMES - 1);
                    pinnedCooldownFrames = 0;
                }
            } else {
                pinnedCooldownFrames = 0;
            }
        } else {
            pinnedCooldownFrames = 0;
        }
        state.coolingDown = cooldown > 0;
        if (cooldown > 0 && !readPrevFrame) {
            cooldown--;
        }
        probeActiveThisFrame = pinnedProbe;
        framesTotal++;
        Fallback result = DirectSwapchainPolicy.evaluate(state);
        if (result == Fallback.NONE) {
            phase = Phase.ARMED;
            mainColorImage = mainColor;
            mainDepthImage = mainDepth;
        } else {
            noteFallback(result);
            if (loggedActive) {
                wasOffscreenAfterActive = true;
                if (offscreenStreak == 0L) {
                    offscreenStreakCause = result;
                } else if (offscreenStreakCause == Fallback.COOLDOWN && result != Fallback.COOLDOWN) {
                    offscreenStreakCause = result;
                }
                offscreenStreak++;
            }
        }
        if (BenchTelemetry.ENABLED) {
            FALLBACK_COUNTS[result.ordinal()]++;
            if (framesTotal - benchTelemetryLastLogFrame >= BenchTelemetry.LOG_INTERVAL_FRAMES) {
                benchTelemetryLastLogFrame = framesTotal;
                LOGGER.info("[borealium-vk2] {}", formatBenchTelemetrySummary());
            }
        }
        return result;
    }

    /** ARMED -> offscreen for the rest of this frame. */
    public static void disarm(Fallback reason) {
        if (phase == Phase.ARMED) {
            endFrameState();
            mainStale = false;
            noteFallback(reason);
            if (loggedActive) {
                wasOffscreenAfterActive = true;
                if (offscreenStreak == 0L) {
                    offscreenStreakCause = reason;
                }
                offscreenStreak++;
            }
            if (BenchTelemetry.ENABLED) {
                FALLBACK_COUNTS[reason.ordinal()]++;
            }
        }
    }

    public static void activate(long image, long view, int fbWidth, int fbHeight) {
        if (phase != Phase.ARMED) {
            throw new IllegalStateException("Direct swapchain frame was not armed");
        }
        phase = Phase.ACTIVE;
        swapImage = image;
        swapView = view;
        width = fbWidth;
        height = fbHeight;
        mainStale = true;
        framesDirect++;
        lastFallback = Fallback.NONE;
        if (!loggedActive) {
            loggedActive = true;
            LOGGER.info("[borealium-vk2] Direct-to-swapchain: ACTIVE ({}, negative-Y viewport)", formatName());
        } else if (wasOffscreenAfterActive) {
            long streak = offscreenStreak;
            Fallback cause = offscreenStreakCause;
            wasOffscreenAfterActive = false;
            offscreenStreak = 0L;
            offscreenStreakCause = Fallback.NONE;
            if (BenchTelemetry.ENABLED || resumedLogCount < MAX_RESUMED_LOGS) {
                resumedLogCount++;
                double pct = framesTotal > 0L ? (100.0 * framesDirect / framesTotal) : 100.0;
                LOGGER.info(
                        "[borealium-vk2] Direct-to-swapchain: RESUMED after {} offscreen frames (cause={}, direct={}/{}, {}%)",
                        streak,
                        cause.description(),
                        framesDirect,
                        framesTotal,
                        String.format(Locale.ROOT, "%.1f", pct));
            }
        }
    }

    /** The frame was handed to the present engine. */
    public static void finishFrame() {
        if (phase == Phase.ACTIVE) {
            if (!cooldownStartedThisFrame) {
                cleanDirectStreak++;
                if (cleanDirectStreak >= COOLDOWN_RESET_CLEAN_FRAMES) {
                    nextCooldown = COOLDOWN_FRAMES;
                }
            } else {
                cleanDirectStreak = 0;
            }
            endFrameState();
        }
    }

    private static void endFrameState() {
        phase = Phase.IDLE;
        passFlipped = false;
        flippedDepthReadAllowed = false;
        swapImage = 0L;
        swapView = 0L;
    }

    /** {@code GameRenderer.render()} starts; outside an armed frame it fills the real main target. */
    public static void onRenderStart() {
        if (phase == Phase.IDLE) {
            mainStale = false;
        }
    }

    public static boolean isArmed() {
        return phase == Phase.ARMED;
    }

    public static boolean isActive() {
        return phase == Phase.ACTIVE;
    }

    public static Phase phase() {
        return phase;
    }

    // ---------------------------------------------------------------- attachments and passes

    public static long attachmentImage(long vkImage) {
        return phase == Phase.ACTIVE && vkImage == mainColorImage ? swapImage : vkImage;
    }

    public static long attachmentView(long vkImageView, long vkImage) {
        return phase == Phase.ACTIVE && vkImage == mainColorImage ? swapView : vkImageView;
    }

    public static boolean isMainColor(long vkImage) {
        return phase != Phase.IDLE && vkImage != 0L && vkImage == mainColorImage;
    }

    public static boolean isMainDepth(long vkImage) {
        return phase != Phase.IDLE && vkImage != 0L && vkImage == mainDepthImage;
    }

    public static long mainColorImage() {
        return mainColorImage;
    }

    public static long mainDepthImage() {
        return mainDepthImage;
    }

    public static long swapImage() {
        return swapImage;
    }

    public static int framebufferWidth() {
        return width;
    }

    public static int framebufferHeight() {
        return height;
    }

    public static void setPassFlipped(boolean flipped) {
        passFlipped = flipped;
    }

    public static boolean passFlipped() {
        return passFlipped;
    }

    // ---------------------------------------------------------------- readers of the main target

    /** Main color holds an older frame, because the last one went straight to the swapchain. */
    public static boolean isMainStale() {
        return mainStale;
    }

    public static boolean isStaleMainColor(long vkImage) {
        return mainStale && vkImage != 0L && vkImage == mainColorImage;
    }

    /** Main depth has row 0 at the top of the screen, until an offscreen frame redraws it. */
    public static boolean isMainDepthFlipped() {
        return mainStale;
    }

    /** A reader that does not expect mirrored rows is about to read main depth. */
    public static boolean isUnexpectedDepthRead(long vkImage) {
        return mainStale && !flippedDepthReadAllowed && vkImage != 0L && vkImage == mainDepthImage;
    }

    /** Set around a depth reader that accounts for the mirrored rows. */
    public static void setFlippedDepthReadAllowed(boolean allowed) {
        flippedDepthReadAllowed = allowed;
    }

    /** Records that {@code vkImage} was sampled or copied during the current frame (direct or offscreen). */
    public static void observeMainColorRead(long vkImage) {
        if (vkImage != 0L && vkImage == mainColorImage) {
            mainColorReadThisFrame = true;
        }
    }

    /**
     * Returns whether main color was read during the frame that just finished, before
     * {@link #beginFrame} rotates the flag for the new frame.
     */
    public static boolean wasMainColorReadSinceLastBegin() {
        return mainColorReadThisFrame;
    }

    /** Returns whether main color was read on the previous frame (after {@link #beginFrame}). */
    public static boolean wasMainColorReadLastFrame() {
        return mainColorReadLastFrame;
    }

    /** Something used the main target in a way the policy did not foresee: stay offscreen a while. */
    public static void reportUnexpectedAccess(Fallback reason) {
        noteFallback(reason);
        if (loggedActive) {
            wasOffscreenAfterActive = true;
            if (offscreenStreak == 0L || offscreenStreakCause == Fallback.COOLDOWN) {
                offscreenStreakCause = reason;
            }
        }
        startCooldown();
    }

    private static void startCooldown() {
        if (cooldownStartedThisFrame) {
            return;
        }
        cooldownStartedThisFrame = true;
        cleanDirectStreak = 0;
        if (probeActiveThisFrame) {
            // A periodic recovery probe confirmed the reader is still active: return immediately
            // to quiet hold without escalating nextCooldown.
            cooldown = COOLDOWN_QUIET_FRAMES - 1;
            return;
        }
        cooldown = nextCooldown;
        nextCooldown = Math.min(nextCooldown * 2, MAX_COOLDOWN_FRAMES);
    }

    /**
     * Records and logs (at most once per process) the exact caller that triggered
     * {@link Fallback#MAIN_SAMPLED} when {@code -Dborealium.benchTelemetry=true} is enabled.
     */
    public static void reportMainSampledCallerOnce(
            String triggerKind, String passLabel, String pipelineName, String stackFrame) {
        if (loggedMainSampledCaller) {
            return;
        }
        loggedMainSampledCaller = true;
        String detail = formatMainSampledCaller(triggerKind, passLabel, pipelineName, stackFrame);
        lastMainSampledCaller = detail;
        if (BenchTelemetry.ENABLED) {
            LOGGER.info("[borealium-vk2] Direct-to-swapchain MAIN_SAMPLED caller: {}", detail);
        }
    }

    static String formatMainSampledCaller(
            String triggerKind, String passLabel, String pipelineName, String stackFrame) {
        return "kind=" + (triggerKind != null ? triggerKind : "unknown")
                + ", pass=" + (passLabel != null && !passLabel.isEmpty() ? passLabel : "<none>")
                + ", pipeline=" + (pipelineName != null && !pipelineName.isEmpty() ? pipelineName : "<none>")
                + ", caller=" + (stackFrame != null && !stackFrame.isEmpty() ? stackFrame : "unknown")
                + ", phase=" + phase;
    }

    public static String lastMainSampledCaller() {
        return lastMainSampledCaller;
    }

    public static boolean hasLoggedMainSampledCaller() {
        return loggedMainSampledCaller;
    }

    /**
     * Formats the periodic benchmark telemetry summary of direct vs fallback frames and per-reason
     * counts.
     */
    public static String formatBenchTelemetrySummary() {
        long fallbackFrames = Math.max(0L, framesTotal - framesDirect);
        double pct = framesTotal > 0L ? (100.0 * framesDirect / framesTotal) : 0.0;
        StringBuilder sb = new StringBuilder(192);
        sb.append("Direct-to-swapchain telemetry: direct=")
                .append(framesDirect)
                .append(", fallback=")
                .append(fallbackFrames)
                .append(", total=")
                .append(framesTotal)
                .append(" (")
                .append(String.format(Locale.ROOT, "%.1f", pct))
                .append("%), cooldown=")
                .append(cooldown)
                .append(", pinned=")
                .append(pinnedCooldownFrames)
                .append(", lastFallback=")
                .append(lastFallback.name())
                .append(", reasons={");
        boolean first = true;
        Fallback[] all = Fallback.values();
        for (int i = 0; i < all.length; i++) {
            long c = FALLBACK_COUNTS[i];
            if (c > 0L && all[i] != Fallback.NONE) {
                if (!first) {
                    sb.append(", ");
                }
                first = false;
                sb.append(all[i].name()).append('=').append(c);
            }
        }
        sb.append('}');
        if (lastMainSampledCaller != null) {
            sb.append(", firstMainSampled=[").append(lastMainSampledCaller).append(']');
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- early acquire

    public static void markAcquiredHere() {
        acquiredHere = true;
    }

    /** True until the present blit: this frame already owns its image. */
    public static boolean ignoresSurfaceCalls() {
        return acquiredHere;
    }

    public static void releaseSurface() {
        acquiredHere = false;
    }

    /** A reconfigure request arrived while the image was in use; repeat it next frame. */
    public static void noteReconfigureSkipped() {
        reconfigureSkipped = true;
    }

    public static void noteReconfigured() {
        reconfigureSkipped = false;
    }

    public static boolean isReconfigurePending() {
        return reconfigureSkipped;
    }

    // ---------------------------------------------------------------- diagnostics

    private static void noteFallback(Fallback reason) {
        lastFallback = reason;
        if (reason == Fallback.INCOMPATIBLE || reason == Fallback.COOLDOWN) {
            return; // The cause was logged when it happened.
        }
        if (LOGGED.add(reason)) {
            LOGGER.info("[borealium-vk2] Direct-to-swapchain: offscreen fallback ({})", reason.description());
        }
    }

    private static String formatName() {
        return switch (swapchainFormat) {
            case VK_FORMAT_B8G8R8A8_UNORM -> "BGRA8";
            case VK_FORMAT_R8G8B8A8_UNORM -> "RGBA8";
            default -> "VkFormat " + swapchainFormat;
        };
    }

    public static Fallback lastFallback() {
        return lastFallback;
    }

    public static long framesTotal() {
        return framesTotal;
    }

    public static long framesDirect() {
        return framesDirect;
    }

    /** {@code directSwap=ON (N/M frames)}, or the reason why the latest frame went offscreen. */
    public static String statusText() {
        if (!isConfigured()) {
            return "directSwap=off";
        }
        String frames = String.format(Locale.ROOT, "%d/%d frames", framesDirect, framesTotal);
        if (lastFallback == Fallback.NONE) {
            return "directSwap=ON (" + frames + ")";
        }
        String reason = incompatibleReason;
        if (lastFallback != Fallback.INCOMPATIBLE || reason == null) {
            reason = lastFallback.description();
        }
        return "directSwap=offscreen (" + frames + ", " + reason + ")";
    }

    static void setConfiguredForTesting(Boolean value) {
        configuredOverrideForTesting = value;
    }

    static int cooldownForTesting() {
        return cooldown;
    }

    static int nextCooldownForTesting() {
        return nextCooldown;
    }

    static int resumedLogCountForTesting() {
        return resumedLogCount;
    }

    static int pinnedCooldownFramesForTesting() {
        return pinnedCooldownFrames;
    }

    static void recordFallbackCountForTesting(Fallback reason) {
        FALLBACK_COUNTS[reason.ordinal()]++;
    }

    static void resetForTesting() {
        configuredOverrideForTesting = null;
        configured = null;
        swapchainFormat = VK_FORMAT_B8G8R8A8_UNORM;
        incompatibleReason = null;
        incompatibleOwner = null;
        endFrameState();
        mainColorImage = 0L;
        mainDepthImage = 0L;
        width = 0;
        height = 0;
        mainStale = false;
        acquiredHere = false;
        reconfigureSkipped = false;
        cooldown = 0;
        nextCooldown = COOLDOWN_FRAMES;
        cleanDirectStreak = 0;
        cooldownStartedThisFrame = false;
        mainColorReadThisFrame = false;
        mainColorReadLastFrame = false;
        pinnedCooldownFrames = 0;
        probeActiveThisFrame = false;
        framesTotal = 0L;
        framesDirect = 0L;
        lastFallback = Fallback.DISABLED;
        loggedActive = false;
        wasOffscreenAfterActive = false;
        offscreenStreak = 0L;
        offscreenStreakCause = Fallback.NONE;
        resumedLogCount = 0;
        LOGGED.clear();
        Arrays.fill(FALLBACK_COUNTS, 0L);
        loggedMainSampledCaller = false;
        lastMainSampledCaller = null;
        benchTelemetryLastLogFrame = 0L;
    }
}
