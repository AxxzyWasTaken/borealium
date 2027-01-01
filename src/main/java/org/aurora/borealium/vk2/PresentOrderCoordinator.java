package org.aurora.borealium.vk2;

/**
 * Coordinates reordering {@code GpuSurface.present()} ahead of
 * {@code VulkanCommandEncoder.awaitSubmitCompletion(currentSubmitIndex - 2)}.
 *
 * <p>Lifecycle during {@code Minecraft.renderFrame()}:
 * <ol>
 *   <li>Right before {@code encoder.submit()} (only when {@code windowSurface.isAcquired()}):
 *       {@link #beginPresentWindow()} arms deferral for the upcoming {@code submit()}.</li>
 *   <li>Inside {@code VulkanCommandEncoder.submit()}: {@code vkQueueSubmit2KHR} submits frame N,
 *       then {@link #consumeDeferRequest()} returns {@code true} and registers a completion callback
 *       that runs {@code awaitSubmitCompletion(N - 2)}, pool reset, destruction queue rotation,
 *       checkpoint rotation, and {@code transientMemory.beginSubmit()}.</li>
 *   <li>{@code windowSurface.present()} submits {@code vkQueuePresentKHR} immediately so the
 *       compositor receives frame N without stalling on frame N-2.</li>
 *   <li>Immediately after {@code present()} (and defensively at {@code renderFrame} exit or any
 *       subsequent encoder command), {@link #completePendingPostSubmit()} executes the registered
 *       completion callback exactly once.</li>
 * </ol>
 */
public final class PresentOrderCoordinator {
    private boolean deferNextSubmitWait = false;
    private Runnable pendingPostSubmitCompletion = null;

    /** Shared render-thread coordinator instance used by the MC/RenderPearl mixins. */
    public static final PresentOrderCoordinator INSTANCE = new PresentOrderCoordinator();

    public void beginPresentWindow() {
        if (!VulkanFastPathConfig.isPresentBeforeWaitEnabled()) {
            deferNextSubmitWait = false;
            return;
        }
        // Defensively finish any uncompleted prior wait before arming a new one
        completePendingPostSubmit();
        deferNextSubmitWait = true;
    }

    public boolean consumeDeferRequest() {
        if (!deferNextSubmitWait) {
            return false;
        }
        deferNextSubmitWait = false;
        return VulkanFastPathConfig.isPresentBeforeWaitEnabled();
    }

    public void cancelPendingDeferRequest() {
        deferNextSubmitWait = false;
    }

    public void registerPendingPostSubmit(Runnable completionCallback) {
        if (pendingPostSubmitCompletion != null) {
            // Never overwrite an unexecuted wait/reset callback
            completePendingPostSubmit();
        }
        pendingPostSubmitCompletion = completionCallback;
        if (VulkanFastPathConfig.statsEnabled) {
            VulkanFastPathConfig.STAT_PRESENT_BEFORE_WAIT_COUNT.incrementAndGet();
        }
    }

    public boolean hasPendingPostSubmit() {
        return pendingPostSubmitCompletion != null;
    }

    /**
     * Executes any deferred post-submit wait + pool reset + queue rotation exactly once.
     * Safe to invoke multiple times or when no wait is pending.
     */
    public void completePendingPostSubmit() {
        deferNextSubmitWait = false;
        Runnable task = pendingPostSubmitCompletion;
        if (task == null) {
            return;
        }
        pendingPostSubmitCompletion = null;
        task.run();
    }

    public void reset() {
        deferNextSubmitWait = false;
        pendingPostSubmitCompletion = null;
    }
}
