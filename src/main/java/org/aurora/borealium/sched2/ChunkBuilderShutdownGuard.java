package org.aurora.borealium.sched2;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Prevents the Sodium {@code ChunkBuilder} / {@code ChunkJobQueue} Quit-to-Title deadlock.
 *
 * <p>Root cause in Sodium 0.9.x:
 * <ol>
 *   <li>{@code ChunkJobQueue.shutdown()} sets {@code isRunning = false}, drains queued permits,
 *       and calls {@code semaphore.release(Runtime.getRuntime().availableProcessors())}.
 *       On Linux, HotSpot's {@code os::active_processor_count()} calls {@code sched_getaffinity(0)}
 *       for the calling thread (cached ~1 s). Whenever the Render thread's affinity mask is narrowed
 *       after {@code ChunkBuilder} creation (e.g., {@code aurora-focus} P0 isolation, {@code taskset},
 *       cgroup CPU quota drops, or CPU hotplug), {@code availableProcessors()} returns fewer cores
 *       than {@code ChunkBuilder.threads.size()}, leaving worker threads permanently parked in
 *       {@code ChunkJobQueue.waitForNextJob()} ({@code Semaphore.acquire()}).</li>
 *   <li>{@code ChunkBuilder.shutdownThreads()} performs an unbounded {@code thread.join()} on every
 *       worker without releasing additional permits or interrupting parked workers, even though
 *       {@code ChunkBuilder$WorkerRunnable.run()} explicitly catches {@code InterruptedException}
 *       from {@code waitForNextJob()} and re-checks {@code queue.isRunning()} to exit cleanly.</li>
 * </ol>
 */
public final class ChunkBuilderShutdownGuard {
    private static final Logger LOGGER = LoggerFactory.getLogger("Borealium/ChunkShutdown");

    /**
     * Minimum semaphore permit floor ensured once {@code ChunkJobQueue.shutdown()} has marked
     * {@code isRunning = false}. Wakes every parked worker even if {@code availableProcessors()}
     * shrunk to 1 while dozens of workers were created earlier.
     */
    public static final int MIN_SHUTDOWN_PERMITS = 1024;

    /** Hard upper cap per release call to guarantee zero {@code int} permit overflow. */
    private static final int MAX_SHUTDOWN_PERMIT_TARGET = 1 << 20;

    /**
     * Graceful join window (ms) before issuing defensive {@link Thread#interrupt()} on stragglers.
     * In-flight chunk meshing tasks normally finish in 1-15 ms; if Layer 1 already released
     * sufficient permits, idle workers exit in microseconds before this window is ever reached.
     */
    public static final long DEFAULT_GRACEFUL_JOIN_MS = 50L;

    /** Per-slice bounded join duration (ms) while waking straggler workers in Phase 2. */
    public static final long DEFAULT_RETRY_JOIN_MS = 25L;

    private ChunkBuilderShutdownGuard() {}

    /**
     * Ensures that once {@code isRunning} is {@code false}, {@code semaphore} holds at least
     * {@code max(MIN_SHUTDOWN_PERMITS, minPermits)} available permits (clamped safely below
     * {@code Integer.MAX_VALUE}), waking all workers parked in {@code ChunkJobQueue.waitForNextJob()}.
     *
     * <p>Strictly a no-op while {@code isRunning} is still {@code true}.</p>
     *
     * @return the number of additional permits released, or {@code 0} if none were needed
     */
    public static int ensureShutdownPermits(Semaphore semaphore, AtomicBoolean isRunning, int minPermits) {
        if (semaphore == null || isRunning == null || isRunning.get()) {
            return 0;
        }
        int target = Math.min(Math.max(MIN_SHUTDOWN_PERMITS, minPermits), MAX_SHUTDOWN_PERMIT_TARGET);
        int available = semaphore.availablePermits();
        if (available >= target) {
            return 0;
        }
        long needed = (long) target - (long) available;
        int delta = (int) Math.min(needed, (long) MAX_SHUTDOWN_PERMIT_TARGET);
        if (delta <= 0) {
            return 0;
        }
        semaphore.release(delta);
        return delta;
    }

    /**
     * Safely joins all {@code ChunkBuilder} worker threads with default graceful/retry timings.
     */
    public static void joinWorkersSafely(List<Thread> threads) {
        joinWorkersSafely(threads, DEFAULT_GRACEFUL_JOIN_MS, DEFAULT_RETRY_JOIN_MS);
    }

    /**
     * Joins all {@code ChunkBuilder} worker threads without risking an infinite deadlock on
     * permit-starved {@code ChunkJobQueue.waitForNextJob()} calls.
     *
     * <p>Phase 1 waits up to {@code gracefulJoinMs} total so any in-flight meshing jobs complete
     * normally without interruption. Phase 2 interrupts any still-alive worker thread (which
     * {@code WorkerRunnable.run()} catches to re-check {@code queue.isRunning()} and exit) and
     * joins in bounded {@code retryJoinMs} slices until every worker has terminated.</p>
     *
     * @return the number of Phase 2 interrupt sweeps performed ({@code 0} when all workers exited gracefully)
     */
    public static int joinWorkersSafely(List<Thread> threads, long gracefulJoinMs, long retryJoinMs) {
        if (threads == null || threads.isEmpty()) {
            return 0;
        }
        long graceful = Math.max(1L, gracefulJoinMs);
        long retry = Math.max(1L, retryJoinMs);
        Thread self = Thread.currentThread();
        int workerCount = threads.size();

        // Phase 1: Graceful join window (lets in-flight meshing jobs finish cleanly without interrupt).
        long gracefulDeadlineNanos = System.nanoTime() + graceful * 1_000_000L;
        for (int i = 0; i < workerCount; i++) {
            Thread thread = threads.get(i);
            if (thread == null || thread == self || !thread.isAlive()) {
                continue;
            }
            long remainingNanos = gracefulDeadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L) {
                break;
            }
            long remainingMs = Math.max(1L, (remainingNanos + 999_999L) / 1_000_000L);
            joinQuietly(thread, remainingMs);
        }

        // Phase 2: Defensively interrupt any straggler worker still parked in waitForNextJob().
        int interruptSweeps = 0;
        while (hasAnyAliveWorker(threads, self)) {
            if (interruptSweeps == 0) {
                LOGGER.warn(
                        "ChunkBuilder worker(s) remained alive after {} ms shutdown grace; "
                                + "interrupting stragglers to prevent Quit-to-Title deadlock",
                        graceful
                );
            }
            interruptSweeps++;
            for (int i = 0; i < workerCount; i++) {
                Thread thread = threads.get(i);
                if (thread != null && thread != self && thread.isAlive()) {
                    thread.interrupt();
                }
            }
            for (int i = 0; i < workerCount; i++) {
                Thread thread = threads.get(i);
                if (thread != null && thread != self && thread.isAlive()) {
                    joinQuietly(thread, retry);
                }
            }
        }
        return interruptSweeps;
    }

    private static boolean hasAnyAliveWorker(List<Thread> threads, Thread self) {
        int workerCount = threads.size();
        for (int i = 0; i < workerCount; i++) {
            Thread thread = threads.get(i);
            if (thread != null && thread != self && thread.isAlive()) {
                return true;
            }
        }
        return false;
    }

    private static void joinQuietly(Thread thread, long timeoutMs) {
        try {
            thread.join(timeoutMs);
        } catch (InterruptedException ignored) {
            // Preserve Sodium's ChunkBuilder.shutdownThreads() contract: continue waiting for workers.
        }
    }
}
