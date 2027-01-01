package org.aurora.borealium.sched2;

import net.caffeinemc.mods.sodium.client.gpu.device.batch.VKIndirectDrawBatch;
import net.caffeinemc.mods.sodium.client.gpu.device.batch.VKMultiDrawBatch;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

import java.io.IOException;
import java.lang.ref.PhantomReference;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

final class NativeBufferDoubleFreeStressTest {

    private static final class TestAtomicBufferRef implements AtomicBufferReference {
        final long address;
        final int length;
        volatile boolean freedField;
        final AtomicBoolean claimed = new AtomicBoolean(false);
        final AtomicInteger freeCount = new AtomicInteger(0);

        TestAtomicBufferRef(long address, int length) {
            this.address = address;
            this.length = length;
        }

        @Override
        public boolean borealium$claimDeallocation() {
            return this.claimed.compareAndSet(false, true);
        }

        @Override
        public boolean borealium$isDeallocated() {
            return this.claimed.get();
        }
    }

    private static void guardedDeallocate(TestAtomicBufferRef ref, AtomicLong allocated) {
        if (!NativeBufferDeallocGuard.tryClaimDeallocation(ref)) {
            return;
        }
        ref.freedField = true;
        int count = ref.freeCount.incrementAndGet();
        assertEquals(1, count, "Double-free detected for address " + ref.address);
        MemoryUtil.nmemFree(ref.address);
        allocated.getAndAdd(-ref.length);
    }

    private static void guardedReclaim(TestAtomicBufferRef ref, AtomicLong allocated) {
        if (NativeBufferDeallocGuard.isAlreadyDeallocatedOrNull(ref)) {
            return;
        }
        if (ref.freedField) {
            return;
        }
        guardedDeallocate(ref, allocated);
    }

    @Test
    void concurrentDeallocateReclaimAndFreeExecutesNmemFreeStrictlyOnce() throws Exception {
        final int bufferCount = 4000;
        final int workerThreads = 8;
        final AtomicLong allocated = new AtomicLong(0L);
        final TestAtomicBufferRef[] refs = new TestAtomicBufferRef[bufferCount];

        for (int i = 0; i < bufferCount; i++) {
            int len = 64 + ((i * 37) & 1023);
            long addr = MemoryUtil.nmemAlloc(len);
            assertNotEquals(0L, addr, "nmemAlloc failed");
            allocated.getAndAdd(len);
            refs[i] = new TestAtomicBufferRef(addr, len);
        }

        ExecutorService pool = Executors.newFixedThreadPool(workerThreads);
        CountDownLatch ready = new CountDownLatch(workerThreads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();

        try {
            for (int t = 0; t < workerThreads; t++) {
                final int tid = t;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        start.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    // Every thread races across the same buffer array with mixed free / reclaim / deallocate
                    for (int i = 0; i < bufferCount; i++) {
                        int idx = (tid % 2 == 0) ? i : (bufferCount - 1 - i);
                        TestAtomicBufferRef ref = refs[idx];
                        switch ((tid + i) % 3) {
                            case 0 -> guardedDeallocate(ref, allocated);
                            case 1 -> guardedReclaim(ref, allocated);
                            default -> {
                                // Simulate free() + reachabilityFence followed by duplicate call
                                guardedDeallocate(ref, allocated);
                                Reference.reachabilityFence(ref);
                                guardedDeallocate(ref, allocated);
                            }
                        }
                    }
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            for (Future<?> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertEquals(0L, allocated.get(), "Allocated byte counter must return to exact zero");
        for (int i = 0; i < bufferCount; i++) {
            assertEquals(1, refs[i].freeCount.get(), "Buffer " + i + " must be freed strictly once");
            assertTrue(refs[i].borealium$isDeallocated());
            assertFalse(NativeBufferDeallocGuard.tryClaimDeallocation(refs[i]));
            assertTrue(NativeBufferDeallocGuard.isAlreadyDeallocatedOrNull(refs[i]));
        }
    }

    @Test
    void nullAndNonAtomicReferencesAreHandledSafelyByGuard() {
        assertFalse(NativeBufferDeallocGuard.tryClaimDeallocation(null));
        assertTrue(NativeBufferDeallocGuard.isAlreadyDeallocatedOrNull(null));

        // Fallback when mixin isn't applied to a plain object
        Object plain = new Object();
        assertTrue(NativeBufferDeallocGuard.tryClaimDeallocation(plain));
        assertFalse(NativeBufferDeallocGuard.isAlreadyDeallocatedOrNull(plain));

        // Null reclaim must be a no-op without NPE
        AtomicLong allocated = new AtomicLong(128L);
        assertDoesNotThrow(() -> guardedReclaim(null, allocated));
        assertEquals(128L, allocated.get());
    }

    @Test
    void concurrentPhantomQueueReclaimAndWorkerFreeWithConcurrentMapNeverDoubleFrees() throws Exception {
        final ReferenceQueue<Object> reclaimQueue = new ReferenceQueue<>();
        final ConcurrentReference2ReferenceMap<Reference<Object>, TestAtomicBufferRef> activeBuffers =
            new ConcurrentReference2ReferenceMap<>(256, true);
        final AtomicLong allocated = new AtomicLong(0L);
        final AtomicBoolean stopReclaimer = new AtomicBoolean(false);
        final List<TestAtomicBufferRef> allRefs = java.util.Collections.synchronizedList(new ArrayList<>());

        final int workers = 6;
        final int perWorker = 500;
        ExecutorService pool = Executors.newFixedThreadPool(workers + 1);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> workerFutures = new ArrayList<>();

        // Dedicated render-thread reclaim loop polling PhantomReferences concurrently with workers
        Future<?> reclaimerFuture = pool.submit(() -> {
            try {
                start.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            while (!stopReclaimer.get()) {
                Reference<?> polled;
                while ((polled = reclaimQueue.poll()) != null) {
                    TestAtomicBufferRef buf = activeBuffers.remove(polled);
                    guardedReclaim(buf, allocated);
                }
                Thread.yield();
            }
        });

        try {
            for (int t = 0; t < workers; t++) {
                final int tid = t;
                workerFutures.add(pool.submit(() -> {
                    try {
                        start.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    for (int i = 0; i < perWorker; i++) {
                        int len = 128 + ((tid * 31 + i) & 255);
                        long addr = MemoryUtil.nmemAlloc(len);
                        assertNotEquals(0L, addr);
                        allocated.getAndAdd(len);
                        TestAtomicBufferRef ref = new TestAtomicBufferRef(addr, len);
                        allRefs.add(ref);

                        Object owner = new Object();
                        PhantomReference<Object> phantom = new PhantomReference<>(owner, reclaimQueue);
                        // Also simulate constructor-GC edge case occasionally by omitting map put
                        // for already-freed buffers vs normal activeBuffers registration
                        activeBuffers.put(phantom, ref);
                        Reference.reachabilityFence(owner);

                        MemoryUtil.memPutInt(addr, i);
                        // Free from worker thread while owner becomes eligible for GC
                        try {
                            guardedDeallocate(ref, allocated);
                        } finally {
                            Reference.reachabilityFence(owner);
                        }
                        // Also race an explicit reclaim call directly on the same ref
                        if ((i & 7) == 0) {
                            guardedReclaim(ref, allocated);
                        }
                    }
                }));
            }

            start.countDown();
            for (Future<?> f : workerFutures) {
                f.get(30, TimeUnit.SECONDS);
            }
        } finally {
            stopReclaimer.set(true);
            reclaimerFuture.get(10, TimeUnit.SECONDS);
            pool.shutdownNow();
        }

        // Final drain of any remaining queued phantom refs
        Reference<?> polled;
        while ((polled = reclaimQueue.poll()) != null) {
            guardedReclaim(activeBuffers.remove(polled), allocated);
        }

        assertEquals(workers * perWorker, allRefs.size());
        assertEquals(0L, allocated.get(), "All native allocations must be freed cleanly");
        for (TestAtomicBufferRef ref : allRefs) {
            assertEquals(1, ref.freeCount.get(), "Each off-heap buffer must be freed strictly once");
        }
    }

    @Test
    void renderRegionBatchEpochMixinHasNoFeatureBitsGuardAndVkDrawBatchClearResetsState() throws IOException {
        String epochMixinSrc = Files.readString(
            Path.of("src/main/java/org/aurora/borealium/mixin/p2sched/RenderRegionBatchEpochMixin.java"));
        assertFalse(epochMixinSrc.contains("featureBits"),
            "RenderRegionBatchEpochMixin must bump epochs unconditionally across feature toggles");
        assertTrue(epochMixinSrc.contains("RenderBatchEpoch.bumpBatchEpoch()"));
        assertTrue(epochMixinSrc.contains("RenderBatchEpoch.bumpAll()"));

        VKIndirectDrawBatch indirect = new VKIndirectDrawBatch(4);
        try {
            indirect.put(0, 6, 0, 0L);
            indirect.size = 1;
            indirect.isFilled = true;
            assertFalse(indirect.isEmpty());
            assertTrue(indirect.isFilled);

            indirect.clear();
            assertEquals(0, indirect.size);
            assertFalse(indirect.isFilled);
            assertTrue(indirect.isEmpty());
        } finally {
            indirect.delete();
        }

        VKMultiDrawBatch multi = new VKMultiDrawBatch(4);
        try {
            multi.put(0, 6, 0, 0L);
            multi.size = 1;
            multi.isFilled = true;
            assertFalse(multi.isEmpty());
            assertTrue(multi.isFilled);

            multi.clear();
            assertEquals(0, multi.size);
            assertFalse(multi.isFilled);
            assertTrue(multi.isEmpty());
        } finally {
            multi.delete();
        }
    }
}
