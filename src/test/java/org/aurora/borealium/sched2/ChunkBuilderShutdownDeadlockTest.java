package org.aurora.borealium.sched2;

import org.aurora.borealium.compat.BorealiumMixinPlugin;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Exact reproduction and regression tests for the Minecraft 26.3 + Sodium 0.9.x Quit-to-Title
 * deadlock in {@code ChunkBuilder.shutdownThreads()} / {@code ChunkJobQueue.shutdown()}.
 */
class ChunkBuilderShutdownDeadlockTest {

    private static final String MIXIN_BASE = "org.aurora.borealium.mixin";

    /**
     * Exact faithful mirror of Sodium 0.9.4's {@code ChunkJobQueue} + {@code ChunkBuilder$WorkerRunnable}
     * shutdown protocol, with an injectable {@code shutdownAvailableProcessors} representing Linux's
     * {@code Runtime.getRuntime().availableProcessors()} after per-TID {@code sched_setaffinity}
     * narrowing (e.g., {@code aurora-focus} pinning {@code Render thread} to P0's 5 cores while
     * {@code ChunkBuilder} was created with 8 workers).
     */
    private static final class SodiumQueueHarness {
        final ConcurrentLinkedDeque<Runnable> jobs = new ConcurrentLinkedDeque<>();
        final Semaphore semaphore = new Semaphore(0);
        final AtomicBoolean isRunning = new AtomicBoolean(true);
        final List<Thread> threads = new ArrayList<>();
        final AtomicInteger workersParked = new AtomicInteger(0);
        final AtomicInteger interruptCount = new AtomicInteger(0);

        SodiumQueueHarness(int workerCount) throws InterruptedException {
            CountDownLatch started = new CountDownLatch(workerCount);
            for (int i = 0; i < workerCount; i++) {
                Thread worker = new Thread(() -> {
                    started.countDown();
                    while (isRunning.get()) {
                        Runnable job;
                        try {
                            job = waitForNextJob();
                        } catch (InterruptedException ignored) {
                            interruptCount.incrementAndGet();
                            continue;
                        }
                        if (job == null) {
                            continue;
                        }
                        job.run();
                    }
                }, "Test-Chunk-Executor-#" + i);
                worker.setDaemon(true);
                worker.start();
                threads.add(worker);
            }
            assertTrue(started.await(2, TimeUnit.SECONDS), "All test workers should start promptly");
        }

        void add(Runnable job) {
            jobs.addLast(job);
            semaphore.release(1);
        }

        Runnable waitForNextJob() throws InterruptedException {
            if (!isRunning.get()) {
                return null;
            }
            workersParked.incrementAndGet();
            try {
                semaphore.acquire();
            } finally {
                workersParked.decrementAndGet();
            }
            return jobs.poll();
        }

        /** Wait until all workers are actively blocked in {@code Semaphore.acquire()}. */
        void awaitAllWorkersParked() throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (System.nanoTime() < deadline) {
                boolean allWaiting = workersParked.get() == threads.size();
                if (allWaiting) {
                    for (Thread t : threads) {
                        if (t.getState() != Thread.State.WAITING) {
                            allWaiting = false;
                            break;
                        }
                    }
                }
                if (allWaiting) {
                    return;
                }
                Thread.sleep(1);
            }
            fail("Timed out waiting for all workers to park in Semaphore.acquire()");
        }

        /** Mirrors Sodium 0.9.4's exact {@code ChunkJobQueue.shutdown()} bytecode. */
        Collection<Runnable> shutdownVanilla(int narrowedAvailableProcessors) {
            ArrayDeque<Runnable> drained = new ArrayDeque<>();
            isRunning.set(false);
            while (semaphore.tryAcquire()) {
                Runnable job = jobs.poll();
                if (job != null) {
                    drained.add(job);
                }
            }
            semaphore.release(narrowedAvailableProcessors);
            return drained;
        }

        void forceCleanup() {
            isRunning.set(false);
            semaphore.release(threads.size() + 16);
            for (Thread t : threads) {
                t.interrupt();
            }
            for (Thread t : threads) {
                try {
                    t.join(1000);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    @Test
    void unpatchedSodiumDeadlocksWhenAvailableProcessorsShrinksBelowWorkerCount() throws Exception {
        // Exact M4 Max J616C scenario: 8 ChunkBuilder workers created while unpinned (14 cores),
        // then Render thread pinned to P0 (5 cores) -> Runtime.availableProcessors() returns 5.
        SodiumQueueHarness harness = new SodiumQueueHarness(8);
        try {
            harness.awaitAllWorkersParked();
            harness.shutdownVanilla(5);

            // Give the 5 woken workers plenty of time to exit; 3 MUST remain permanently parked!
            Thread.sleep(50);
            int aliveAfterVanillaShutdown = 0;
            int waitingOnSemaphore = 0;
            for (Thread t : harness.threads) {
                if (t.isAlive()) {
                    aliveAfterVanillaShutdown++;
                    if (t.getState() == Thread.State.WAITING) {
                        waitingOnSemaphore++;
                    }
                }
            }
            assertEquals(3, aliveAfterVanillaShutdown,
                    "Unpatched Sodium must starve exactly 8 - 5 = 3 worker threads");
            assertEquals(3, waitingOnSemaphore,
                    "All 3 starved workers must remain permanently WAITING in Semaphore.acquire()");
        } finally {
            harness.forceCleanup();
        }
    }

    @Test
    void layer1EnsureShutdownPermitsTerminatesDeterministicallyAcross100Iterations() throws Exception {
        for (int iter = 0; iter < 100; iter++) {
            int workers = (iter % 2 == 0) ? 8 : 16;
            int narrowedProcs = (iter % 3 == 0) ? 1 : 5;
            SodiumQueueHarness harness = new SodiumQueueHarness(workers);
            try {
                // Alternate between all-parked workers and mixed active-job + parked-worker races.
                if (iter % 2 == 0) {
                    harness.awaitAllWorkersParked();
                } else {
                    for (int j = 0; j < workers * 2; j++) {
                        harness.add(() -> {
                            // Short work burst to race isRunning check vs semaphore.acquire()
                            long x = System.nanoTime();
                            if (x == 0L) {
                                Thread.yield();
                            }
                        });
                    }
                }

                long startNs = System.nanoTime();
                harness.shutdownVanilla(narrowedProcs);
                int added = ChunkBuilderShutdownGuard.ensureShutdownPermits(
                        harness.semaphore,
                        harness.isRunning,
                        ChunkBuilderShutdownGuard.MIN_SHUTDOWN_PERMITS
                );
                assertTrue(added > 0, "Layer 1 must top up shutdown permits when narrowedProcs=" + narrowedProcs);

                int sweeps = ChunkBuilderShutdownGuard.joinWorkersSafely(harness.threads, 50L, 10L);
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);

                assertEquals(0, sweeps,
                        "Layer 1 permit floor should wake all workers without needing Phase 2 interrupts (iter=" + iter + ")");
                assertEquals(0, harness.interruptCount.get(),
                        "No worker interrupts should be needed when Layer 1 applies (iter=" + iter + ")");
                assertTrue(elapsedMs < 100L,
                        "Shutdown must finish in <100 ms (iter=" + iter + ", elapsedMs=" + elapsedMs + ")");
                for (Thread t : harness.threads) {
                    assertFalse(t.isAlive(), "Worker thread must be terminated (iter=" + iter + ")");
                }
            } finally {
                harness.forceCleanup();
            }
        }
    }

    @Test
    void layer2JoinWorkersSafelyBreaksDeadlockEvenWithoutLayer1Across100Iterations() throws Exception {
        for (int iter = 0; iter < 100; iter++) {
            int workers = 8;
            int narrowedProcs = (iter % 2 == 0) ? 5 : 1;
            SodiumQueueHarness harness = new SodiumQueueHarness(workers);
            try {
                harness.awaitAllWorkersParked();
                // Intentionally skip Layer 1 ensureShutdownPermits to prove Layer 2 alone breaks the deadlock!
                harness.shutdownVanilla(narrowedProcs);

                long startNs = System.nanoTime();
                int sweeps = ChunkBuilderShutdownGuard.joinWorkersSafely(harness.threads, 5L, 5L);
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);

                assertTrue(sweeps >= 1,
                        "Layer 2 must detect starved workers and perform an interrupt sweep (iter=" + iter + ")");
                assertTrue(harness.interruptCount.get() >= (workers - narrowedProcs),
                        "All starved workers must wake via InterruptedException (iter=" + iter + ")");
                assertTrue(elapsedMs < 100L,
                        "Layer 2 recovery must finish in <100 ms (iter=" + iter + ", elapsedMs=" + elapsedMs + ")");
                for (Thread t : harness.threads) {
                    assertFalse(t.isAlive(), "Worker thread must be terminated (iter=" + iter + ")");
                }
            } finally {
                harness.forceCleanup();
            }
        }
    }

    @Test
    void inFlightJobFinishesGracefullyWithoutInterrupt() throws Exception {
        SodiumQueueHarness harness = new SodiumQueueHarness(4);
        CountDownLatch jobEntered = new CountDownLatch(1);
        AtomicBoolean jobCompletedCleanly = new AtomicBoolean(false);
        AtomicBoolean jobSawInterrupt = new AtomicBoolean(false);
        try {
            harness.add(() -> {
                jobEntered.countDown();
                try {
                    Thread.sleep(15);
                    jobCompletedCleanly.set(true);
                } catch (InterruptedException e) {
                    jobSawInterrupt.set(true);
                }
            });
            assertTrue(jobEntered.await(1, TimeUnit.SECONDS));

            harness.shutdownVanilla(1);
            ChunkBuilderShutdownGuard.ensureShutdownPermits(
                    harness.semaphore,
                    harness.isRunning,
                    ChunkBuilderShutdownGuard.MIN_SHUTDOWN_PERMITS
            );
            int sweeps = ChunkBuilderShutdownGuard.joinWorkersSafely(harness.threads, 200L, 10L);

            assertEquals(0, sweeps, "In-flight 15 ms job must finish within 200 ms graceful window");
            assertTrue(jobCompletedCleanly.get(), "In-flight job must complete cleanly");
            assertFalse(jobSawInterrupt.get(), "In-flight job must not be spuriously interrupted");
        } finally {
            harness.forceCleanup();
        }
    }

    @Test
    void ensureShutdownPermitsNoOpWhileRunningAndOverflowSafe() {
        Semaphore sem = new Semaphore(0);
        AtomicBoolean running = new AtomicBoolean(true);

        assertEquals(0, ChunkBuilderShutdownGuard.ensureShutdownPermits(sem, running, 1024));
        assertEquals(0, sem.availablePermits(), "Must never release permits while queue is still running");

        running.set(false);
        int first = ChunkBuilderShutdownGuard.ensureShutdownPermits(sem, running, Integer.MAX_VALUE);
        assertTrue(first > 0 && sem.availablePermits() >= ChunkBuilderShutdownGuard.MIN_SHUTDOWN_PERMITS);
        assertTrue(sem.availablePermits() > 0, "Must never overflow semaphore permits negative");

        // Second call is idempotent no-op
        assertEquals(0, ChunkBuilderShutdownGuard.ensureShutdownPermits(sem, running, Integer.MAX_VALUE));
    }

    @Test
    void mixinPluginGatesShutdownMixinsOnSodiumAndKeepsActiveWithPolydium() {
        String queueMixin = MIXIN_BASE + ".p2sched.ChunkJobQueueShutdownMixin";
        String builderMixin = MIXIN_BASE + ".p2sched.ChunkBuilderShutdownMixin";
        Set<String> sodiumOnly = Set.of("sodium");
        Set<String> polydiumAndSodium = Set.of("polydium", "sodium");
        Set<String> polydiumOnly = Set.of("polydium");

        for (String mixin : List.of(queueMixin, builderMixin)) {
            assertFalse(BorealiumMixinPlugin.shouldApplyMixin(mixin, id -> false),
                    mixin + " must require sodium");
            assertFalse(BorealiumMixinPlugin.shouldApplyMixin(mixin, polydiumOnly::contains),
                    mixin + " must require sodium even when polydium is listed");
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, sodiumOnly::contains),
                    mixin + " must apply on standalone sodium");
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, polydiumAndSodium::contains),
                    mixin + " must stay active under polydium + sodium");
        }
    }

    @Test
    void realSodium094BytecodeTargetsMatchShadowedFieldsAndMethods() throws Exception {
        Class<?> queueClass = Class.forName(
                "net.caffeinemc.mods.sodium.client.render.chunk.compile.executor.ChunkJobQueue"
        );
        Field semField = queueClass.getDeclaredField("semaphore");
        assertEquals(Semaphore.class, semField.getType());
        Field runningField = queueClass.getDeclaredField("isRunning");
        assertEquals(AtomicBoolean.class, runningField.getType());
        Method queueShutdown = queueClass.getDeclaredMethod("shutdown");
        assertEquals(Collection.class, queueShutdown.getReturnType());

        Class<?> builderClass = Class.forName(
                "net.caffeinemc.mods.sodium.client.render.chunk.compile.executor.ChunkBuilder"
        );
        Field threadsField = builderClass.getDeclaredField("threads");
        assertEquals(List.class, threadsField.getType());
        Method shutdownThreads = builderClass.getDeclaredMethod("shutdownThreads");
        assertEquals(void.class, shutdownThreads.getReturnType());
    }
}
