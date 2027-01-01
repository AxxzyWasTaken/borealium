package org.aurora.borealium.vk2;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRSurface;
import org.lwjgl.vulkan.KHRSwapchain;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkPresentInfoKHR;
import org.lwjgl.vulkan.VkQueue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Single-threaded dedicated async swapchain present queue with strict Vulkan host-synchronization
 * guarantees:
 * <ul>
 *   <li>Only used for uncapped present modes ({@code IMMEDIATE} / {@code MAILBOX}) so legacy
 *       blocking {@code FIFO} waits never hold the per-queue lock across compositor events.</li>
 *   <li>Capacity-1 backpressure: at most one {@code vkQueuePresentKHR} is in flight per surface,
 *       overlapping Wayland/WSI commit latency with post-submit frame cleanup
 *       ({@code awaitSubmitCompletion(N-2)}, command-pool reset, destroy-queue rotation).</li>
 *   <li>All {@code vkQueuePresentKHR} calls run under {@link VulkanQueueSync#lockForQueue(long)},
 *       serializing strictly with {@code vkQueueSubmit2*} and {@code vkQueueWaitIdle} on the
 *       same {@code VkQueue}.</li>
 *   <li>Bounded drain waits ({@value #DEFAULT_DRAIN_TIMEOUT_MS} ms) prevent infinite hangs if
 *       a Wayland surface is hidden or stalls, and return whether drain completed safely before
 *       swapchain destruction.</li>
 *   <li>Zero mutation of non-volatile {@code VulkanGpuSurface} fields from the worker thread:
 *       {@code SUBOPTIMAL}, {@code OUT_OF_DATE}, {@code SURFACE_LOST}, and unexpected
 *       {@link Throwable} failures are tagged with {@code swapchainGeneration} and surfaced cleanly
 *       on the render thread.</li>
 * </ul>
 */
public final class AsyncPresentQueue {
    private static final Logger LOGGER = LoggerFactory.getLogger("borealium-vk2");

    /** Sentinel returned by {@link #submitPresent} when the queue has already been shut down. */
    public static final int RESULT_QUEUE_SHUTDOWN = Integer.MIN_VALUE;

    /** Bounded timeout for draining an in-flight present before logging and surfacing a stall. */
    public static final long DEFAULT_DRAIN_TIMEOUT_MS = 10_000L;

    private static final AtomicInteger THREAD_COUNTER = new AtomicInteger(1);

    @FunctionalInterface
    public interface PresentAction {
        /**
         * Executes {@code vkQueuePresentKHR} (or a mock equivalent in tests) and returns the
         * Vulkan {@code VkResult}. Invoked while holding {@link VulkanQueueSync#lockForQueue(long)}.
         */
        int present(long swapchain, long waitSemaphore, int imageIndex);
    }

    private final long queueHandle;
    private final PresentAction presentAction;
    private final long drainTimeoutMs;
    private final Object stateLock = new Object();
    private final Thread workerThread;

    private boolean pending;
    private boolean jobReady;
    private long jobSwapchain;
    private long jobWaitSemaphore;
    private int jobImageIndex;
    private long jobGeneration;

    private long currentGeneration = 1L;
    private long reportedGeneration = 0L;
    private int reportedResult = VK10.VK_SUCCESS;
    private Throwable reportedThrowable = null;
    private volatile boolean suboptimalOrOutOfDate;
    private boolean shutdownRequested;

    public static AsyncPresentQueue createForVkQueue(VkQueue presentQueue) {
        if (presentQueue == null) {
            throw new IllegalArgumentException("presentQueue must not be null");
        }
        long handle = presentQueue.address();
        return new AsyncPresentQueue(handle, (swapchain, waitSemaphore, imageIndex) -> {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkPresentInfoKHR info = VkPresentInfoKHR.calloc(stack).sType$Default();
                info.pWaitSemaphores(stack.longs(waitSemaphore));
                info.swapchainCount(1);
                info.pSwapchains(stack.longs(swapchain));
                info.pImageIndices(stack.ints(imageIndex));
                return KHRSwapchain.vkQueuePresentKHR(presentQueue, info);
            }
        });
    }

    public AsyncPresentQueue(long queueHandle, PresentAction presentAction) {
        this(queueHandle, presentAction, DEFAULT_DRAIN_TIMEOUT_MS);
    }

    public AsyncPresentQueue(long queueHandle, PresentAction presentAction, long drainTimeoutMs) {
        if (presentAction == null) {
            throw new IllegalArgumentException("presentAction must not be null");
        }
        this.queueHandle = queueHandle;
        this.presentAction = presentAction;
        this.drainTimeoutMs = Math.max(50L, drainTimeoutMs);
        this.workerThread = new Thread(this::workerLoop, "Borealium-AsyncPresent-" + THREAD_COUNTER.getAndIncrement());
        this.workerThread.setDaemon(true);
        VulkanQueueSync.registerAsyncPresent(queueHandle, this);
        this.workerThread.start();
    }

    public long queueHandle() {
        return queueHandle;
    }

    public long currentGeneration() {
        synchronized (stateLock) {
            return currentGeneration;
        }
    }

    public boolean isCurrentGenerationSuboptimalOrOutOfDate() {
        return suboptimalOrOutOfDate;
    }

    public boolean isShutdown() {
        synchronized (stateLock) {
            return shutdownRequested;
        }
    }

    /**
     * Waits (with bounded timeout) while {@code pending} is true. Must be called under
     * {@code synchronized (stateLock)}. Returns {@code true} if {@code pending} cleared before
     * timeout, {@code false} if timed out.
     */
    private boolean awaitPendingLocked(boolean stopOnShutdown) {
        if (!pending || Thread.currentThread() == workerThread) {
            return true;
        }
        long deadlineNs = System.nanoTime() + (drainTimeoutMs * 1_000_000L);
        boolean interrupted = false;
        try {
            while (pending && (!stopOnShutdown || !shutdownRequested)) {
                long remainingNs = deadlineNs - System.nanoTime();
                if (remainingNs <= 0L) {
                    LOGGER.warn("[borealium-vk2] Timed out after {} ms waiting for async vkQueuePresentKHR to finish",
                            drainTimeoutMs);
                    return false;
                }
                long waitMs = Math.max(1L, remainingNs / 1_000_000L);
                try {
                    stateLock.wait(waitMs);
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
            return !pending;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static RuntimeException wrapWorkerThrowable(Throwable t) {
        if (t instanceof RuntimeException re) {
            return re;
        }
        if (t instanceof Error err) {
            throw err;
        }
        return new IllegalStateException("Async vkQueuePresentKHR threw unexpected exception", t);
    }

    /**
     * Enqueues a swapchain present for the current swapchain generation, blocking only if a
     * prior present is still in flight (capacity-1 backpressure).
     *
     * @return {@code VK_SUCCESS} if enqueued, {@link #RESULT_QUEUE_SHUTDOWN} if shut down, or a
     *         prior {@code VK_ERROR_OUT_OF_DATE_KHR} / fatal negative {@code VkResult} from the
     *         current generation (in which case the new present is NOT dispatched to the dead swapchain).
     */
    public int submitPresent(long swapchain, long waitSemaphore, int imageIndex) {
        int result = VK10.VK_SUCCESS;
        Throwable fatal = null;
        synchronized (stateLock) {
            boolean drained = awaitPendingLocked(true);
            if (shutdownRequested) {
                result = RESULT_QUEUE_SHUTDOWN;
            } else if (!drained) {
                result = VK10.VK_ERROR_DEVICE_LOST;
            } else if (reportedGeneration == currentGeneration && reportedThrowable != null) {
                fatal = reportedThrowable;
                reportedThrowable = null;
                reportedResult = VK10.VK_SUCCESS;
                reportedGeneration = 0L;
            } else if (reportedGeneration == currentGeneration && isErrorResult(reportedResult)) {
                result = reportedResult;
                reportedResult = VK10.VK_SUCCESS;
                reportedGeneration = 0L;
            } else {
                jobSwapchain = swapchain;
                jobWaitSemaphore = waitSemaphore;
                jobImageIndex = imageIndex;
                jobGeneration = currentGeneration;
                jobReady = true;
                pending = true;
                stateLock.notifyAll();
            }
        }
        if (fatal != null) {
            throw wrapWorkerThrowable(fatal);
        }
        if (result == VK10.VK_SUCCESS && VulkanFastPathConfig.statsEnabled) {
            VulkanFastPathConfig.STAT_ASYNC_PRESENTS_DISPATCHED.incrementAndGet();
        }
        return result;
    }

    /**
     * Blocks (bounded) until any currently queued or executing present finishes.
     * Safe to invoke from any non-worker thread; never holds {@link VulkanQueueSync#lockForQueue(long)}.
     *
     * @return {@code true} if no present remains in flight; {@code false} if the wait timed out.
     */
    public boolean drain() {
        if (Thread.currentThread() == workerThread) {
            return true;
        }
        synchronized (stateLock) {
            return awaitPendingLocked(false);
        }
    }

    /**
     * Drains any in-flight present, rethrows any preserved worker {@link Throwable} on the caller's
     * thread, and returns (consuming) any unreported non-{@code VK_SUCCESS} status for the current
     * swapchain generation.
     */
    public int drainAndConsumeStatus() {
        if (Thread.currentThread() == workerThread) {
            return VK10.VK_SUCCESS;
        }
        int rc;
        Throwable fatal = null;
        synchronized (stateLock) {
            boolean drained = awaitPendingLocked(false);
            if (!drained) {
                return VK10.VK_ERROR_DEVICE_LOST;
            }
            if (reportedGeneration == currentGeneration) {
                fatal = reportedThrowable;
                reportedThrowable = null;
                rc = reportedResult;
                reportedResult = VK10.VK_SUCCESS;
                reportedGeneration = 0L;
            } else {
                rc = VK10.VK_SUCCESS;
            }
        }
        if (fatal != null) {
            throw wrapWorkerThrowable(fatal);
        }
        return rc;
    }

    /**
     * Drains any in-flight present and advances the swapchain generation counter so no stale
     * status or handle can ever bleed into a newly recreated swapchain.
     *
     * @return {@code true} if drain completed cleanly (safe to destroy old swapchain/semaphores),
     *         {@code false} if drain timed out while worker was still inside present.
     */
    public boolean drainAndAdvanceGeneration() {
        synchronized (stateLock) {
            boolean drained = awaitPendingLocked(false);
            currentGeneration++;
            reportedResult = VK10.VK_SUCCESS;
            reportedGeneration = 0L;
            reportedThrowable = null;
            suboptimalOrOutOfDate = false;
            return drained;
        }
    }

    /**
     * Drains any in-flight present (bounded), terminates and joins the worker thread, and
     * unregisters from {@link VulkanQueueSync}. Idempotent.
     */
    public void shutdown() {
        boolean interrupted = false;
        synchronized (stateLock) {
            awaitPendingLocked(false);
            if (!shutdownRequested) {
                shutdownRequested = true;
                currentGeneration++;
                reportedResult = VK10.VK_SUCCESS;
                reportedGeneration = 0L;
                reportedThrowable = null;
                suboptimalOrOutOfDate = false;
                stateLock.notifyAll();
            }
        }
        if (Thread.currentThread() != workerThread) {
            try {
                workerThread.join(Math.min(5000L, drainTimeoutMs));
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        VulkanQueueSync.unregisterAsyncPresent(queueHandle, this);
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private void workerLoop() {
        while (true) {
            final long sc;
            final long sem;
            final int imgIdx;
            final long gen;

            synchronized (stateLock) {
                while (!jobReady && !shutdownRequested) {
                    try {
                        stateLock.wait();
                    } catch (InterruptedException ignored) {
                        // Re-check shutdownRequested / jobReady
                    }
                }
                if (!jobReady) {
                    return;
                }
                sc = jobSwapchain;
                sem = jobWaitSemaphore;
                imgIdx = jobImageIndex;
                gen = jobGeneration;
                jobReady = false;
            }

            // Execute vkQueuePresentKHR strictly OUTSIDE stateLock and INSIDE queueLock!
            int rc;
            Throwable caught = null;
            ReentrantLock queueLock = VulkanQueueSync.lockForQueue(queueHandle);
            queueLock.lock();
            try {
                rc = presentAction.present(sc, sem, imgIdx);
            } catch (Throwable t) {
                caught = t;
                rc = VK10.VK_ERROR_DEVICE_LOST;
                LOGGER.error("[borealium-vk2] Async vkQueuePresentKHR threw unexpected exception", t);
            } finally {
                queueLock.unlock();
            }

            synchronized (stateLock) {
                if (gen == currentGeneration) {
                    if (caught != null) {
                        reportedGeneration = gen;
                        reportedResult = rc;
                        reportedThrowable = caught;
                    } else if (rc != VK10.VK_SUCCESS) {
                        if (reportedGeneration != gen || severity(rc) > severity(reportedResult)) {
                            reportedGeneration = gen;
                            reportedResult = rc;
                        }
                        if (rc == KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR
                                || rc == KHRSwapchain.VK_SUBOPTIMAL_KHR
                                || rc == KHRSurface.VK_ERROR_SURFACE_LOST_KHR) {
                            suboptimalOrOutOfDate = true;
                        }
                    }
                }
                pending = false;
                stateLock.notifyAll();
            }
        }
    }

    private static boolean isErrorResult(int vkResult) {
        return vkResult < 0;
    }

    private static int severity(int vkResult) {
        if (vkResult == VK10.VK_SUCCESS) {
            return 0;
        }
        if (vkResult == KHRSwapchain.VK_SUBOPTIMAL_KHR) {
            return 1;
        }
        if (vkResult == KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR
                || vkResult == KHRSurface.VK_ERROR_SURFACE_LOST_KHR) {
            return 2;
        }
        return vkResult < 0 ? 3 : 1;
    }
}
