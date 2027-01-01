package org.aurora.borealium.vk2;

/**
 * Policy and runtime kill-switch for keeping Polydium's asynchronous {@code PresentThread}
 * active on uncapped high-FPS frames ({@code -Dborealium.keepPolydiumPresentAsync}, default
 * {@code true}).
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
 */
public final class PolydiumPresentAsyncPolicy {
    public static final String SYSPROP = "borealium.keepPolydiumPresentAsync";

    private static final boolean DEFAULT_ENABLED = parseEnabled(System.getProperty(SYSPROP));
    private static volatile Boolean overrideForTesting;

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

    public static void setEnabledForTesting(Boolean override) {
        overrideForTesting = override;
    }

    public static void resetForTesting() {
        overrideForTesting = null;
    }
}
