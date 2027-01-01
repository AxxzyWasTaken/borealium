package org.aurora.borealium.vk2;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;

/**
 * Decides whether a frame may be rendered straight into the swapchain image. Everything that reads
 * the main render target, or that cannot be mirrored, sends the frame back to the normal
 * offscreen-plus-blit path.
 */
public final class DirectSwapchainPolicy {
    /** {@code true}, {@code false}, or unset (on in Polydium Mode 2 only). */
    public static final String SYSPROP = "borealium.directSwapchain";

    /** Mods that read the main target between passes, or record their own Vulkan commands into it. */
    private static final List<String> INCOMPATIBLE_MODS = List.of(
            "sgvulkanite", "distanthorizons", "voxy", "replaymod", "flashback");

    private DirectSwapchainPolicy() {
    }

    public enum Fallback {
        NONE("active"),
        DISABLED("disabled (-D" + SYSPROP + " or Polydium mode)"),
        RUNTIME_OFF("switched off at runtime"),
        INCOMPATIBLE("incompatible pipeline or shader"),
        COOLDOWN("cooling down after an unexpected main target access"),
        FAST_PATHS_OFF("vk2 deferred clears / scoped barriers unavailable"),
        NOT_VULKAN_SURFACE("window surface is not a RenderPearl Vulkan surface"),
        SWAPCHAIN_USAGE("surface does not support color attachment + transfer source usage"),
        SURFACE_NOT_READY("surface invalid, minimized, suboptimal or waiting for reconfiguration"),
        SIZE_MISMATCH("window, swapchain and main target sizes differ"),
        MAIN_TARGET_FORMAT("main target is not RGBA8"),
        IRIS_SHADERS("Iris shader pack active"),
        INCOMPATIBLE_MOD("a mod that reads the main target or records raw Vulkan is installed"),
        IMPROVED_TRANSPARENCY("improved transparency (OIT) enabled"),
        POST_EFFECT("post effect requested"),
        MENU_BLUR("menu background blur"),
        SCREENSHOT("screenshot pending"),
        FRAME_CAPTURE("Tracy frame capture active"),
        GPU_DRIVEN("GPU-driven terrain or Vulkan Hi-Z active"),
        ACQUIRE_FAILED("swapchain image could not be acquired or viewed"),
        MAIN_TOUCHED_EARLY("main target was used before its first pass"),
        NO_MAIN_PASS("no pass rendered to the main target"),
        MAIN_SAMPLED("main color was read mid-frame"),
        MAIN_DEPTH_READ("main depth was read mid-frame"),
        MAIN_WRITTEN("main color was written by a copy mid-frame"),
        UNSUPPORTED_PASS("a pass combined the main target with other attachments"),
        PRESENT_SOURCE("a different texture was presented");

        private final String description;

        Fallback(String description) {
            this.description = description;
        }

        public String description() {
            return description;
        }
    }

    /** Per-frame inputs, reused between frames to keep the render loop allocation-free. */
    public static final class FrameState {
        public boolean configured;
        public boolean runtimeEnabled;
        public boolean incompatible;
        public boolean coolingDown;
        public boolean fastPathsAvailable;
        public boolean vulkanSurface;
        public boolean swapchainUsageSupported;
        public boolean surfaceReady;
        public boolean sizesMatch;
        public boolean mainIsRgba8;
        public boolean irisShaders;
        public boolean incompatibleMod;
        public boolean improvedTransparency;
        public boolean postEffect;
        public boolean menuBlur;
        public boolean screenshotPending;
        public boolean frameCapture;
        public boolean gpuDriven;
    }

    /**
     * Blur mods read main while a screen is open and while the blur fades out after it closes. Any
     * other read of main still ends direct mode through {@link Fallback#MAIN_SAMPLED}.
     *
     * <p>When fed actual per-frame main-color read observations via the 4-argument
     * {@link #update(boolean, boolean, boolean, long)}, screens that never blur (such as
     * {@code ChatScreen}) resume direct rendering after a short grace period instead of idling
     * offscreen for a full second, while blur fades that outlast {@link #CLOSE_GRACE_NANOS} stay
     * cleanly offscreen until reads actually stop (avoiding premature activation and cooldown
     * escalation).
     */
    public static final class ScreenBlurGate {
        /** Fallback wall-time grace when main-color reads are not observed. */
        static final long CLOSE_GRACE_NANOS = 1_000_000_000L;
        /** Short grace after closing a screen that never sampled main color (e.g. ChatScreen). */
        static final long UNBLURRED_CLOSE_GRACE_NANOS = 50_000_000L;
        /** Quiet window after the last observed blur read before resuming direct mode. */
        static final long QUIET_AFTER_READ_NANOS = 150_000_000L;
        /** Minimum consecutive frames without main-color reads before resuming direct mode. */
        static final int QUIET_AFTER_READ_FRAMES = 4;
        /**
         * Grace window after joining a world ({@code shouldRenderLevel: false -> true}) so
         * post-join fades, GUI warmup, and menu-close blur settle without tripping
         * {@link Fallback#MAIN_SAMPLED} and escalating cooldown.
         */
        static final long WORLD_JOIN_SETTLE_NANOS = 250_000_000L;

        private boolean screenSeen;
        private long lastScreenNanos;
        private boolean blurReadObserved;
        private long lastReadNanos;
        private int quietFramesAfterRead;
        private long settleUntilNanos;
        private boolean settleActive;
        private boolean postRenderBlurPending;
        private long postRenderLastReadNanos;
        private int postRenderQuietFrames;

        /**
         * Returns {@code true} only when {@link #update} will actually read {@code nowNanos}
         * (either a blur mod is loaded with an open screen / post-close grace, or a world-join
         * settle / post-render blur grace window is active). Callers can skip
         * {@link System#nanoTime()} whenever this returns {@code false}.
         */
        public boolean needsTimestamp(boolean blurModLoaded, boolean screenOpen) {
            return (blurModLoaded && (screenOpen || screenSeen))
                    || settleActive
                    || postRenderBlurPending;
        }

        /**
         * Arms a short settle window when entering a world ({@code shouldRenderLevel: false -> true})
         * so delayed world-join fades / toasts / menu-close blur stay cleanly offscreen instead of
         * tripping {@link Fallback#MAIN_SAMPLED}.
         */
        public void noteWorldJoin(long nowNanos) {
            settleActive = true;
            settleUntilNanos = nowNanos + WORLD_JOIN_SETTLE_NANOS;
            postRenderQuietFrames = 0;
        }

        /**
         * Latches a blur stratum observed *during* {@code GameRenderer.render()} (after
         * {@code DirectSwapchainFrame.begin()} checked {@code firstStratumAfterBlur} pre-render),
         * so the next frame stays cleanly on {@link Fallback#MENU_BLUR} until blur reads stop.
         */
        public void notePostRenderBlur(long nowNanos) {
            postRenderBlurPending = true;
            postRenderLastReadNanos = nowNanos;
            postRenderQuietFrames = 0;
        }

        /**
         * Updates the world-join / post-render-blur settle state independently of whether a third-party
         * blur mod is installed, returning {@code true} if the current frame should stay in
         * {@link Fallback#MENU_BLUR}.
         */
        public boolean updateSettleAndPostRenderBlur(
                boolean mainColorReadLastFrame,
                boolean preRenderBlurStratum,
                long nowNanos) {
            if (preRenderBlurStratum) {
                postRenderBlurPending = false;
                postRenderQuietFrames = 0;
                if (settleActive && nowNanos - settleUntilNanos >= 0L) {
                    settleActive = false;
                }
                return true;
            }
            boolean active = false;
            if (settleActive) {
                if (mainColorReadLastFrame) {
                    // Extend via the quiet-after-read gate once a real read happens during settle.
                    settleActive = false;
                    postRenderBlurPending = true;
                    postRenderLastReadNanos = nowNanos;
                    postRenderQuietFrames = 0;
                    return true;
                }
                if (nowNanos - settleUntilNanos < 0L) {
                    active = true;
                } else {
                    settleActive = false;
                }
            }
            if (postRenderBlurPending) {
                if (mainColorReadLastFrame) {
                    postRenderLastReadNanos = nowNanos;
                    postRenderQuietFrames = 0;
                    return true;
                }
                postRenderQuietFrames++;
                if (postRenderQuietFrames >= QUIET_AFTER_READ_FRAMES
                        && nowNanos - postRenderLastReadNanos >= QUIET_AFTER_READ_NANOS) {
                    postRenderBlurPending = false;
                    postRenderQuietFrames = 0;
                } else {
                    active = true;
                }
            }
            return active;
        }

        /** Call once per frame. Returns whether a blur mod may read main in this frame. */
        public boolean update(boolean blurModLoaded, boolean screenOpen, long nowNanos) {
            if (!blurModLoaded) {
                reset();
                return false;
            }
            if (screenOpen) {
                screenSeen = true;
                lastScreenNanos = nowNanos;
                return true;
            }
            if (screenSeen && nowNanos - lastScreenNanos >= CLOSE_GRACE_NANOS) {
                screenSeen = false;
            }
            return screenSeen;
        }

        /**
         * Read-aware update driven by whether the previous frame actually sampled or copied main
         * color.
         */
        public boolean update(
                boolean blurModLoaded,
                boolean screenOpen,
                boolean mainColorReadLastFrame,
                long nowNanos) {
            if (!blurModLoaded) {
                reset();
                return false;
            }
            if (screenOpen) {
                if (!screenSeen) {
                    blurReadObserved = false;
                    quietFramesAfterRead = 0;
                }
                screenSeen = true;
                lastScreenNanos = nowNanos;
                if (mainColorReadLastFrame) {
                    blurReadObserved = true;
                    lastReadNanos = nowNanos;
                    quietFramesAfterRead = 0;
                }
                return true;
            }
            if (!screenSeen) {
                return false;
            }
            if (mainColorReadLastFrame) {
                blurReadObserved = true;
                lastReadNanos = nowNanos;
                quietFramesAfterRead = 0;
                return true;
            }
            quietFramesAfterRead++;
            if (blurReadObserved) {
                if (quietFramesAfterRead >= QUIET_AFTER_READ_FRAMES
                        && nowNanos - lastReadNanos >= QUIET_AFTER_READ_NANOS) {
                    reset();
                }
            } else if (quietFramesAfterRead >= QUIET_AFTER_READ_FRAMES
                    && nowNanos - lastScreenNanos >= UNBLURRED_CLOSE_GRACE_NANOS) {
                reset();
            }
            return screenSeen;
        }

        private void reset() {
            screenSeen = false;
            blurReadObserved = false;
            quietFramesAfterRead = 0;
        }

        public void resetForTesting() {
            reset();
            settleActive = false;
            postRenderBlurPending = false;
            lastScreenNanos = 0L;
            lastReadNanos = 0L;
            settleUntilNanos = 0L;
            postRenderLastReadNanos = 0L;
            postRenderQuietFrames = 0;
        }
    }

    /** IDs of the loaded mods that rule out direct rendering for the whole session. */
    public static List<String> findIncompatibleMods(Predicate<String> isModLoaded) {
        List<String> found = new ArrayList<>();
        for (String id : INCOMPATIBLE_MODS) {
            if (isModLoaded.test(id)) {
                found.add(id);
            }
        }
        return found;
    }

    /**
     * Unset means on in Mode 2 only. An explicit {@code true} also covers running without Polydium,
     * but never Mode 1, where the required encoder mixins are not applied.
     */
    public static boolean isConfigured(String property, boolean polydiumLoaded, boolean mode2) {
        String value = property == null ? "" : property.trim().toLowerCase(Locale.ROOT);
        if (value.isEmpty()) {
            return polydiumLoaded && mode2;
        }
        if (!"true".equals(value)) {
            return false;
        }
        return !polydiumLoaded || mode2;
    }

    public static Fallback evaluate(FrameState s) {
        if (!s.configured) return Fallback.DISABLED;
        if (!s.runtimeEnabled) return Fallback.RUNTIME_OFF;
        if (s.incompatible) return Fallback.INCOMPATIBLE;
        if (!s.vulkanSurface) return Fallback.NOT_VULKAN_SURFACE;
        if (!s.fastPathsAvailable) return Fallback.FAST_PATHS_OFF;
        if (s.incompatibleMod) return Fallback.INCOMPATIBLE_MOD;
        if (s.irisShaders) return Fallback.IRIS_SHADERS;
        if (!s.surfaceReady) return Fallback.SURFACE_NOT_READY;
        if (!s.swapchainUsageSupported) return Fallback.SWAPCHAIN_USAGE;
        if (!s.sizesMatch) return Fallback.SIZE_MISMATCH;
        if (!s.mainIsRgba8) return Fallback.MAIN_TARGET_FORMAT;
        if (s.gpuDriven) return Fallback.GPU_DRIVEN;
        if (s.improvedTransparency) return Fallback.IMPROVED_TRANSPARENCY;
        if (s.postEffect) return Fallback.POST_EFFECT;
        if (s.menuBlur) return Fallback.MENU_BLUR;
        if (s.screenshotPending) return Fallback.SCREENSHOT;
        if (s.frameCapture) return Fallback.FRAME_CAPTURE;
        if (s.coolingDown) return Fallback.COOLDOWN;
        return Fallback.NONE;
    }
}
