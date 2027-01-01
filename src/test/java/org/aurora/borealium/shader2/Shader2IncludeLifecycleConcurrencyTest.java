package org.aurora.borealium.shader2;

import com.mojang.renderpearl.api.pipeline.ShaderSource;
import net.minecraft.resources.Identifier;
import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.compat.ModCompatMatrix;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Concurrency, reentrancy, and idempotency regression tests for Fix #2:
 * {@code GlslCompilerMixin}'s {@link ReentrantReadWriteLock} + {@code closed} guard and
 * {@link Shader2PipelineCoordinator#drainTransformedIncludes(Map)} remove-before-close cleanup.
 */
final class Shader2IncludeLifecycleConcurrencyTest {

    @Test
    void drainCloseableEntriesIsIdempotentAndSurvivesMidDrainException() {
        Map<String, AutoCloseable> entries = new ConcurrentHashMap<>();
        List<AtomicInteger> closeCounts = new ArrayList<>();

        for (int i = 0; i < 6; i++) {
            AtomicInteger count = new AtomicInteger();
            closeCounts.add(count);
            final int idx = i;
            entries.put("inc-" + i, () -> {
                int calls = count.incrementAndGet();
                assertEquals(1, calls, "Entry " + idx + " must be closed strictly once");
                if (idx == 2) {
                    throw new RuntimeException("simulated close failure on entry 2");
                }
            });
        }

        int firstDrain = Shader2PipelineCoordinator.drainCloseableEntries(entries);
        assertEquals(6, firstDrain);
        assertTrue(entries.isEmpty(), "All entries must be removed even after a mid-drain exception");
        for (int i = 0; i < closeCounts.size(); i++) {
            assertEquals(1, closeCounts.get(i).get(), "Entry " + i + " must have been closed exactly once");
        }

        // Second drain must be a strict no-op (zero double-close).
        int secondDrain = Shader2PipelineCoordinator.drainCloseableEntries(entries);
        assertEquals(0, secondDrain);
        for (int i = 0; i < closeCounts.size(); i++) {
            assertEquals(1, closeCounts.get(i).get(), "Entry " + i + " must never be closed twice");
        }
    }

    @Test
    void drainTransformedIncludesIdempotentWithRealNativeBuffers() {
        Map<String, ShaderSource.CachedIncludeSource> includes = new ConcurrentHashMap<>();
        Identifier id1 = Identifier.parse("minecraft:oit_sample.glsl");
        Identifier id2 = Identifier.parse("minecraft:oit_add_transmittance.glsl");
        includes.put("k1", ShaderSource.CachedIncludeSource.create(id1, "// oit sample 1\n"));
        includes.put("k2", ShaderSource.CachedIncludeSource.create(id2, "// oit add 2\n"));

        assertEquals(2, Shader2PipelineCoordinator.drainTransformedIncludes(includes));
        assertTrue(includes.isEmpty());
        // Calling drain again must NOT touch freed native pointers (zero double-free).
        assertEquals(0, Shader2PipelineCoordinator.drainTransformedIncludes(includes));
        assertEquals(0, Shader2PipelineCoordinator.drainTransformedIncludes(null));
    }

    @Test
    void getOrCreateTransformedOitIncludeCachesOnceAndDrainsCleanly() throws Exception {
        Path mcJar = Path.of("/tmp/borealium-ref/pack/mc-26.3.jar");
        assertTrue(Files.isRegularFile(mcJar), "Expected MC 26.3 jar at " + mcJar);

        String vanillaOitSample;
        try (ZipFile zip = new ZipFile(mcJar.toFile())) {
            ZipEntry entry = zip.getEntry("assets/minecraft/shaders/include/oit_sample.glsl");
            assertNotNull(entry, "Expected assets/minecraft/shaders/include/oit_sample.glsl in MC jar");
            vanillaOitSample = new String(zip.getInputStream(entry).readAllBytes(), StandardCharsets.UTF_8);
        }

        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
        BorealiumMetrics.INSTANCE.setIrisShaderPackActive(false);
        ModCompatMatrix.setInstanceForTesting(null);
        Shader2Caps.resetForTesting();
        ShaderPackCompatGuard.resetForTesting();

        Map<String, ShaderSource.CachedIncludeSource> cache = new ConcurrentHashMap<>();
        ShaderSource.CachedIncludeSource original = ShaderSource.CachedIncludeSource.create(
            Identifier.parse(OitShaderOptimizer.INCLUDE_OIT_SAMPLE),
            vanillaOitSample
        );
        try {
            ShaderSource.CachedIncludeSource first = Shader2PipelineCoordinator.getOrCreateTransformedOitInclude(
                cache,
                OitShaderOptimizer.INCLUDE_OIT_SAMPLE,
                original
            );
            assertNotNull(first, "Vanilla OIT include should produce a transformed CachedIncludeSource");
            assertNotEquals(original.includeResultPtr(), first.includeResultPtr());
            assertEquals(1, cache.size());

            ShaderSource.CachedIncludeSource second = Shader2PipelineCoordinator.getOrCreateTransformedOitInclude(
                cache,
                OitShaderOptimizer.INCLUDE_OIT_SAMPLE,
                original
            );
            assertSame(first, second, "Repeated calls must reuse the same cached native include");
            assertEquals(1, cache.size());

            String transformedText = Shader2PipelineCoordinator.readCachedIncludeContent(first);
            assertNotNull(transformedText);
            assertNotEquals(vanillaOitSample, transformedText);
            assertTrue(transformedText.contains("#if OIT_WAVELET_RANK == 2 && OIT_COEFF_COUNT == 8"));

            // Null / unrecognized include returns null without modifying cache.
            assertNull(Shader2PipelineCoordinator.getOrCreateTransformedOitInclude(null, OitShaderOptimizer.INCLUDE_OIT_SAMPLE, original));
            assertNull(Shader2PipelineCoordinator.getOrCreateTransformedOitInclude(cache, "minecraft:not_oit.glsl", original));

            assertEquals(1, Shader2PipelineCoordinator.drainTransformedIncludes(cache));
            assertTrue(cache.isEmpty());
            assertEquals(0, Shader2PipelineCoordinator.drainTransformedIncludes(cache));
        } finally {
            Shader2PipelineCoordinator.drainTransformedIncludes(cache);
            original.close();
            BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
            BorealiumMetrics.INSTANCE.setIrisShaderPackActive(false);
            ModCompatMatrix.setInstanceForTesting(null);
            Shader2Caps.resetForTesting();
            ShaderPackCompatGuard.resetForTesting();
        }
    }

    @Test
    void writerBlocksUntilInFlightReaderFinishesAndReentrantReadLockNeverDeadlocks() throws Exception {
        ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
        AtomicBoolean closed = new AtomicBoolean(false);
        Map<String, ShaderSource.CachedIncludeSource> includes = new ConcurrentHashMap<>();
        Identifier id = Identifier.parse("minecraft:oit_sample.glsl");
        String expected = "// native include kept alive across compileToSpv\n";

        CountDownLatch readerEntered = new CountDownLatch(1);
        CountDownLatch writerQueued = new CountDownLatch(1);
        CountDownLatch allowReaderExit = new CountDownLatch(1);
        AtomicBoolean writerCompleted = new AtomicBoolean(false);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> readerFuture = pool.submit(() -> {
                lock.readLock().lock();
                try {
                    ShaderSource.CachedIncludeSource cached = includes.computeIfAbsent(
                        "k",
                        k -> ShaderSource.CachedIncludeSource.create(id, expected)
                    );
                    readerEntered.countDown();
                    assertTrue(writerQueued.await(5, TimeUnit.SECONDS));

                    // Re-acquire readLock (as processInclude does inside compileToSpv) while
                    // close() is queued waiting for writeLock — must NOT deadlock.
                    lock.readLock().lock();
                    try {
                        assertFalse(closed.get(), "close() must not mark closed while reader holds readLock");
                        assertFalse(writerCompleted.get(), "close() must not free includes while reader holds readLock");
                        String content = Shader2PipelineCoordinator.readCachedIncludeContent(cached);
                        assertEquals(expected, content);
                        assertTrue(allowReaderExit.await(5, TimeUnit.SECONDS));
                        return Shader2PipelineCoordinator.readCachedIncludeContent(cached);
                    } finally {
                        lock.readLock().unlock();
                    }
                } finally {
                    lock.readLock().unlock();
                }
            });

            assertTrue(readerEntered.await(5, TimeUnit.SECONDS));

            Future<Integer> writerFuture = pool.submit(() -> {
                writerQueued.countDown();
                lock.writeLock().lock();
                try {
                    closed.set(true);
                    int drained = Shader2PipelineCoordinator.drainTransformedIncludes(includes);
                    writerCompleted.set(true);
                    return drained;
                } finally {
                    lock.writeLock().unlock();
                }
            });

            // Wait until the writer thread is actually blocked waiting for the writeLock.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!lock.hasQueuedThreads() && System.nanoTime() < deadline) {
                Thread.yield();
            }
            assertTrue(lock.hasQueuedThreads(), "close() thread must be queued behind active readLock");
            assertFalse(writerCompleted.get(), "close() must not complete while reader holds readLock");

            allowReaderExit.countDown();

            assertEquals(expected, readerFuture.get(5, TimeUnit.SECONDS));
            assertEquals(1, writerFuture.get(5, TimeUnit.SECONDS));
            assertTrue(closed.get());
            assertTrue(includes.isEmpty());
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void eightThreadConcurrentCompileAndDoubleCloseStressWithNativeAllocations() throws Exception {
        final int rounds = 250;
        final int readerThreads = 8;
        final int closerThreads = 2;
        final Identifier id = Identifier.parse("minecraft:oit_sample.glsl");

        ExecutorService pool = Executors.newFixedThreadPool(readerThreads + closerThreads);
        try {
            for (int round = 0; round < rounds; round++) {
                ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
                AtomicBoolean closed = new AtomicBoolean(false);
                Map<String, ShaderSource.CachedIncludeSource> includes = new ConcurrentHashMap<>();
                AtomicInteger createdCount = new AtomicInteger();
                AtomicInteger drainedCount = new AtomicInteger();
                CountDownLatch startGate = new CountDownLatch(1);
                List<Future<?>> futures = new ArrayList<>(readerThreads + closerThreads);

                final int currentRound = round;
                for (int t = 0; t < readerThreads; t++) {
                    final int tid = t;
                    futures.add(pool.submit(() -> {
                        startGate.await();
                        for (int step = 0; step < 8; step++) {
                            if (closed.get()) {
                                break;
                            }
                            // Simulates compileToSpv outer readLock + processInclude inner readLock.
                            lock.readLock().lock();
                            try {
                                if (closed.get()) {
                                    break;
                                }
                                String key = "k-" + (step & 3);
                                String payload = "// round=" + currentRound + " key=" + key + " tid=" + tid;
                                ShaderSource.CachedIncludeSource cached;
                                lock.readLock().lock();
                                try {
                                    if (closed.get()) {
                                        break;
                                    }
                                    cached = includes.computeIfAbsent(key, k -> {
                                        createdCount.incrementAndGet();
                                        return ShaderSource.CachedIncludeSource.create(
                                            id,
                                            "// round=" + currentRound + " key=" + k
                                        );
                                    });
                                } finally {
                                    lock.readLock().unlock();
                                }
                                // Native memory must stay readable throughout the readLock scope.
                                String text = Shader2PipelineCoordinator.readCachedIncludeContent(cached);
                                assertEquals("// round=" + currentRound + " key=" + key, text);
                                assertNotNull(payload);
                            } finally {
                                lock.readLock().unlock();
                            }
                        }
                        return null;
                    }));
                }

                for (int c = 0; c < closerThreads; c++) {
                    futures.add(pool.submit(() -> {
                        startGate.await();
                        Thread.yield();
                        lock.writeLock().lock();
                        try {
                            closed.set(true);
                            drainedCount.addAndGet(Shader2PipelineCoordinator.drainTransformedIncludes(includes));
                        } finally {
                            lock.writeLock().unlock();
                        }
                        return null;
                    }));
                }

                startGate.countDown();
                for (Future<?> f : futures) {
                    f.get(15, TimeUnit.SECONDS);
                }

                assertTrue(closed.get(), "closed flag must be true after close()");
                assertTrue(includes.isEmpty(), "includes map must be empty after close()");
                assertEquals(
                    createdCount.get(),
                    drainedCount.get(),
                    "Every native CachedIncludeSource created must be freed strictly once (round " + round + ")"
                );

                // Post-close attempt under readLock must see closed == true and never insert.
                lock.readLock().lock();
                try {
                    if (!closed.get()) {
                        fail("closed flag must remain true");
                    }
                } finally {
                    lock.readLock().unlock();
                }
                assertTrue(includes.isEmpty());
            }
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(10, TimeUnit.SECONDS);
        }
    }
}
