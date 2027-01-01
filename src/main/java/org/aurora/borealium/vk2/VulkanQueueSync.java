package org.aurora.borealium.vk2;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Per-{@code VkQueue} host external synchronization registry required by the Vulkan specification
 * whenever {@code vkQueuePresentKHR} executes on a dedicated async present thread sharing the
 * same {@code VkQueue} handle as {@code vkQueueSubmit2*} and {@code vkQueueWaitIdle}.
 *
 * <p>All submit, waitIdle, and synchronous present sites gate {@link #lockForQueue(long)} behind
 * the monotonic {@code EVER_REGISTERED_ASYNC_PRESENT} latch, which flips {@code true} BEFORE any
 * {@link AsyncPresentQueue} worker thread starts. On single-threaded / FIFO paths and under
 * Polydium (where Polydium's lock-free {@code PresentThread} owns present and
 * {@code VulkanGpuSurfaceVk2Mixin} never creates an {@link AsyncPresentQueue}),
 * {@link #requiresQueueExternalSync()} remains {@code false} permanently — incurring zero
 * {@link ReentrantLock} acquisitions with zero check-then-act race. Once latched, a single-entry
 * volatile fast cache avoids {@code Long} boxing and map lookups on the common single-queue path.</p>
 *
 * <p>Lock-order invariant (deadlock-free by construction): no thread ever holds an
 * {@link AsyncPresentQueue} monitor and a {@link #lockForQueue(long)} lock simultaneously.
 * Callers of {@code vkQueueWaitIdle} always invoke {@link #drainPendingPresents(long)} BEFORE
 * acquiring {@link #lockForQueue(long)}.</p>
 */
public final class VulkanQueueSync {
    private static final class CachedQueueLock {
        final long handle;
        final ReentrantLock lock;

        CachedQueueLock(long handle, ReentrantLock lock) {
            this.handle = handle;
            this.lock = lock;
        }
    }

    private static final ConcurrentHashMap<Long, ReentrantLock> QUEUE_LOCKS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Long, CopyOnWriteArrayList<AsyncPresentQueue>> ACTIVE_PRESENT_QUEUES =
            new ConcurrentHashMap<>();
    private static final AtomicInteger ACTIVE_ASYNC_PRESENT_COUNT = new AtomicInteger(0);
    /**
     * Monotonic latch flipped {@code true} BEFORE any {@link AsyncPresentQueue} worker thread
     * starts. While {@code false}, only the render thread ever accesses any {@code VkQueue},
     * eliminating per-submit {@link ReentrantLock} CAS overhead with zero check-then-act race.
     */
    private static volatile boolean EVER_REGISTERED_ASYNC_PRESENT = false;
    private static volatile CachedQueueLock lastQueueLock = null;

    private VulkanQueueSync() {
    }

    public static boolean hasActiveAsyncPresent() {
        return ACTIVE_ASYNC_PRESENT_COUNT.get() > 0;
    }

    public static boolean requiresQueueExternalSync() {
        return EVER_REGISTERED_ASYNC_PRESENT;
    }

    static void resetEverRegisteredForTest() {
        if (ACTIVE_ASYNC_PRESENT_COUNT.get() == 0) {
            EVER_REGISTERED_ASYNC_PRESENT = false;
        }
    }

    /**
     * Returns the canonical per-{@code VkQueue} external-sync lock with zero boxing on the
     * common single-queue path.
     */
    public static ReentrantLock lockForQueue(long vkQueueHandle) {
        CachedQueueLock cached = lastQueueLock;
        if (cached != null && cached.handle == vkQueueHandle) {
            return cached.lock;
        }
        ReentrantLock lock = QUEUE_LOCKS.computeIfAbsent(vkQueueHandle, k -> new ReentrantLock());
        lastQueueLock = new CachedQueueLock(vkQueueHandle, lock);
        return lock;
    }

    public static void registerAsyncPresent(long vkQueueHandle, AsyncPresentQueue queue) {
        if (queue == null) {
            return;
        }
        EVER_REGISTERED_ASYNC_PRESENT = true;
        CopyOnWriteArrayList<AsyncPresentQueue> list =
                ACTIVE_PRESENT_QUEUES.computeIfAbsent(vkQueueHandle, k -> new CopyOnWriteArrayList<>());
        if (list.addIfAbsent(queue)) {
            ACTIVE_ASYNC_PRESENT_COUNT.incrementAndGet();
        }
    }

    public static void unregisterAsyncPresent(long vkQueueHandle, AsyncPresentQueue queue) {
        if (queue == null) {
            return;
        }
        CopyOnWriteArrayList<AsyncPresentQueue> list = ACTIVE_PRESENT_QUEUES.get(vkQueueHandle);
        if (list != null && list.remove(queue)) {
            ACTIVE_ASYNC_PRESENT_COUNT.decrementAndGet();
            if (list.isEmpty()) {
                ACTIVE_PRESENT_QUEUES.remove(vkQueueHandle, list);
            }
        }
    }

    /**
     * Drains all pending async presents targeting {@code vkQueueHandle}. Must be called
     * OUTSIDE {@link #lockForQueue(long)} to guarantee zero deadlock.
     */
    public static void drainPendingPresents(long vkQueueHandle) {
        if (ACTIVE_ASYNC_PRESENT_COUNT.get() == 0) {
            return;
        }
        CopyOnWriteArrayList<AsyncPresentQueue> list = ACTIVE_PRESENT_QUEUES.get(vkQueueHandle);
        if (list == null || list.isEmpty()) {
            return;
        }
        for (AsyncPresentQueue q : list) {
            q.drain();
        }
    }

    /**
     * Drains all pending async presents across every registered queue. Used before SDL event
     * pumping and device-level idle checks so off-thread Wayland commits never overlap resize/scale
     * mutations on the main thread. Must be called OUTSIDE any {@link #lockForQueue(long)}.
     */
    public static void drainAllPendingPresents() {
        if (ACTIVE_ASYNC_PRESENT_COUNT.get() == 0) {
            return;
        }
        for (CopyOnWriteArrayList<AsyncPresentQueue> list : ACTIVE_PRESENT_QUEUES.values()) {
            for (AsyncPresentQueue q : list) {
                q.drain();
            }
        }
    }

    /**
     * Drains and shuts down all registered async present queues before {@code vkDestroyDevice}.
     * Must be called OUTSIDE any {@link #lockForQueue(long)}.
     */
    public static void shutdownAllAsyncPresents() {
        if (ACTIVE_ASYNC_PRESENT_COUNT.get() == 0 && ACTIVE_PRESENT_QUEUES.isEmpty()) {
            return;
        }
        List<AsyncPresentQueue> snapshot = new ArrayList<>();
        for (CopyOnWriteArrayList<AsyncPresentQueue> list : ACTIVE_PRESENT_QUEUES.values()) {
            snapshot.addAll(list);
        }
        for (AsyncPresentQueue q : snapshot) {
            q.shutdown();
        }
    }

    /** Test-only helper returning number of currently registered async present queues. */
    public static int activeAsyncPresentCount() {
        return ACTIVE_ASYNC_PRESENT_COUNT.get();
    }
}
