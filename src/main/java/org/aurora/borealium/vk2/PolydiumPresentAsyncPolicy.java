package org.aurora.borealium.vk2;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Policy and runtime kill-switch for keeping Polydium's asynchronous {@code PresentThread}
 * active on uncapped high-FPS frames ({@code -Dborealium.keepPolydiumPresentAsync}, default
 * {@code true}), plus Wayland surface-transition synchronization guards.
 *
 * <p>Polydium's {@code FramePath} starts inline ({@code worker = false}) and drops back to inline
 * submit+present whenever {@code (windowAcquireNanos + windowWaitNanos) > 0.2 * windowFrameNanos}
 * ({@code BLOCKED_LIMIT = 0.2}) or a 128-frame probe window shows jitter (backing off up to
 * {@code 128 * 128 = 16,384} inline frames). At 2,000–3,000 FPS on Apple Silicon, GPU wait and
 * swapchain acquire readily exceed 20% of a 333–500 µs frame even when overlapping
 * {@code vkQueueSubmit + vkQueuePresentKHR} on {@code PresentThread} still improves steady-state
 * frame rate. Keeping {@code FramePath} pinned to worker mode whenever {@code eligible == true}
 * preserves all of Polydium's FIFO/VSync, resize, drain, and safety gates while avoiding the
 * 20% downgrade and per-frame {@code System.nanoTime()} accounting in {@code frameSubmitted()}.</p>
 *
 * <p>During fullscreen mode transitions and world disconnect/teardown, forcing async present is
 * briefly paused ({@value #MODE_SWITCH_COOLDOWN_FRAMES} frames) and {@code PresentThread} is
 * drained synchronously so Render-thread Wayland {@code wl_surface} operations never race with
 * {@code vkQueuePresentKHR} on {@code "Polydium Present"}. Steady-state frames check two integer
 * counters (zero locks, zero drains, zero per-frame FPS cost).</p>
 */
public final class PolydiumPresentAsyncPolicy {
    public static final String SYSPROP = "borealium.keepPolydiumPresentAsync";

    /** Number of inline-present frames after a fullscreen switch or world disconnect before resuming async present. */
    public static final int MODE_SWITCH_COOLDOWN_FRAMES = 4;

    private static final boolean DEFAULT_ENABLED = parseEnabled(System.getProperty(SYSPROP));
    private static volatile Boolean overrideForTesting;

    private static final AtomicInteger DISCONNECT_DEPTH = new AtomicInteger();
    private static final AtomicInteger INLINE_COOLDOWN_FRAMES = new AtomicInteger();

    private PolydiumPresentAsyncPolicy() {
    }

    public static boolean parseEnabled(String value) {
        if (value == null || value.trim().isEmpty()) {
            return true;
        }
        return !"false".equalsIgnoreCase(value.trim());
    }

    /**
     * Returns {@code true} when {@code PolydiumFramePathAsyncMixin} should keep Polydium's
     * {@code PresentThread} active on eligible frames.
     */
    public static boolean isEnabled() {
        if (!VulkanFastPathConfig.enabled) {
            return false;
        }
        Boolean override = overrideForTesting;
        return override != null ? override : DEFAULT_ENABLED;
    }

    /**
     * Called immediately before a fullscreen/video-mode transition on the Render thread
     * ({@code Window.updateFullscreenIfChanged()} when {@code fullscreenRequested != fullscreen},
     * or {@code Window.setMode()}). Arms the inline cooldown and drains any in-flight
     * {@code PresentThread} job before SDL touches {@code wl_surface}.
     */
    public static void onBeforeFullscreenTransition() {
        armInlineCooldown(MODE_SWITCH_COOLDOWN_FRAMES);
        PolydiumPresentThreadBridge.drainIfActive();
    }

    /**
     * Called at the start of {@code Minecraft.disconnect} / {@code clearClientLevel} on the Render
     * thread. Pauses async present for the duration of teardown, arms the post-disconnect cooldown,
     * and drains any in-flight {@code PresentThread} job before Wayland events are pumped.
     */
    public static void onEnterDisconnect() {
        DISCONNECT_DEPTH.incrementAndGet();
        armInlineCooldown(MODE_SWITCH_COOLDOWN_FRAMES);
        PolydiumPresentThreadBridge.drainIfActive();
    }

    /**
     * Called in {@code finally} upon exiting {@code Minecraft.disconnect} / {@code clearClientLevel}.
     * Refreshes the inline cooldown for the first {@value #MODE_SWITCH_COOLDOWN_FRAMES} frames on
     * the destination screen and drains {@code PresentThread} if active.
     */
    public static void onExitDisconnect() {
        DISCONNECT_DEPTH.updateAndGet(v -> v > 0 ? v - 1 : 0);
        armInlineCooldown(MODE_SWITCH_COOLDOWN_FRAMES);
        PolydiumPresentThreadBridge.drainIfActive();
    }

    /**
     * Called when {@code Minecraft.updateLevelInEngines(null, ...)} tears down the active client
     * level. Arms the inline cooldown and drains {@code PresentThread} before title/surface work.
     */
    public static void onLevelTeardown() {
        armInlineCooldown(MODE_SWITCH_COOLDOWN_FRAMES);
        PolydiumPresentThreadBridge.drainIfActive();
    }

    /**
     * Queries and consumes one cooldown frame at {@code FramePath.beginFrame(boolean)}.
     *
     * <p>Fast path during normal gameplay: two plain volatile loads returning {@code false} with
     * zero CAS operations, zero allocations, and zero {@code PresentThread} drains.</p>
     */
    public static boolean shouldPauseAsyncPresentForBeginFrame() {
        if (DISCONNECT_DEPTH.get() > 0) {
            return true;
        }
        int remaining = INLINE_COOLDOWN_FRAMES.get();
        if (remaining <= 0) {
            return false;
        }
        while (remaining > 0) {
            if (INLINE_COOLDOWN_FRAMES.compareAndSet(remaining, remaining - 1)) {
                return true;
            }
            remaining = INLINE_COOLDOWN_FRAMES.get();
        }
        return false;
    }

    /**
     * Side-effect-free query used by {@code FramePath.nextFrameAcquiresEarly(boolean)} to check
     * whether async present is currently paused without consuming a cooldown frame.
     */
    public static boolean isAsyncPresentPaused() {
        return DISCONNECT_DEPTH.get() > 0 || INLINE_COOLDOWN_FRAMES.get() > 0;
    }

    public static int remainingInlineCooldownFrames() {
        return INLINE_COOLDOWN_FRAMES.get();
    }

    public static int disconnectDepth() {
        return DISCONNECT_DEPTH.get();
    }

    private static void armInlineCooldown(int frames) {
        if (frames <= 0) {
            return;
        }
        INLINE_COOLDOWN_FRAMES.accumulateAndGet(frames, Math::max);
    }

    public static void setEnabledForTesting(Boolean override) {
        overrideForTesting = override;
    }

    public static void resetForTesting() {
        overrideForTesting = null;
        DISCONNECT_DEPTH.set(0);
        INLINE_COOLDOWN_FRAMES.set(0);
    }
}
