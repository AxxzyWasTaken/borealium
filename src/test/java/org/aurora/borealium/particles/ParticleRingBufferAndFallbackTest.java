package org.aurora.borealium.particles;

import net.minecraft.client.Camera;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import org.aurora.borealium.compat.BorealiumMixinPlugin;
import org.aurora.borealium.compat.ModCompatMatrix;
import org.joml.Quaternionf;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies GPU ring-buffer wraparound, submit-index-aware fence synchronization across frames in
 * flight (including 7+ renders inside a single submit and mid-frame {@code close()}), >65k
 * particle overflow chunking, OIT multi-pass slice immutability, {@code F3+T} reload pipeline
 * verification & recovery, mixed translucent fallback drain ordering, sparse-frame threshold
 * draining, custom particle subclass fallback guards, and {@link BorealiumMixinPlugin}
 * compatibility rules for {@code asyncparticles} and {@code particle_core}.
 */
final class ParticleRingBufferAndFallbackTest {

    // --- Submit-index-aware hazard-detecting mock GPU backend ---
    // Mirrors VulkanCommandEncoder.awaitSubmitCompletion & GlCommandEncoder.awaitSubmit:
    //   - timeout != 0 on a fence belonging to currentSubmitIndex THROWS IllegalStateException!
    //   - writing to an in-flight buffer fails immediately (WAR hazard).
    //   - closing an in-flight buffer during active rendering fails immediately; during teardown
    //     (deferredDestroyMode = true), models VulkanCommandEncoder.queueForDestroy / glDeleteBuffers.

    private static final class MockBuffer {
        final String label;
        final boolean uniform;
        final ByteBuffer memory;
        boolean closed;
        long lastUsedSubmitIndex = -1L;
        MockFence lastFence;

        MockBuffer(String label, boolean uniform, int byteSize) {
            this.label = label;
            this.uniform = uniform;
            this.memory = ByteBuffer.allocate(byteSize).order(ByteOrder.LITTLE_ENDIAN);
        }
    }

    private static final class MockFence {
        final long submitIndex;
        boolean closed;

        MockFence(long submitIndex) {
            this.submitIndex = submitIndex;
        }
    }

    private static final class SubmitAwareHazardBackend
            implements ParticleInstanceRingBuffer.BufferBackend<MockBuffer, MockFence> {
        final int uniformAlign;
        final List<MockBuffer> allBuffers = new ArrayList<>();
        final List<MockFence> allFences = new ArrayList<>();
        final List<MockBuffer> writtenSinceLastFence = new ArrayList<>();
        long currentSubmitIndex = 0L;
        long completedSubmitIndex = -1L;
        boolean allowDeferredDestroyOnClose = false;
        int deferredDestroys = 0;

        SubmitAwareHazardBackend(int uniformAlign) {
            this.uniformAlign = uniformAlign;
        }

        /** Models Minecraft's end-of-frame CommandEncoder.submit(). */
        long submitFrame() {
            long submitted = currentSubmitIndex;
            currentSubmitIndex++;
            return submitted;
        }

        /** Models GPU completing execution up to and including {@code submitIndex}. */
        void completeUpTo(long submitIndex) {
            assertTrue(submitIndex < currentSubmitIndex, "Cannot complete an unsubmitted batch");
            if (submitIndex > completedSubmitIndex) {
                completedSubmitIndex = submitIndex;
            }
        }

        void completeAllSubmitted() {
            if (currentSubmitIndex > 0) {
                completedSubmitIndex = currentSubmitIndex - 1;
            }
        }

        boolean isInFlight(MockBuffer buffer) {
            if (buffer.lastFence != null) {
                return buffer.lastFence.submitIndex > completedSubmitIndex;
            }
            return buffer.lastUsedSubmitIndex > completedSubmitIndex;
        }

        @Override
        public int minUniformOffsetAlignment() {
            return uniformAlign;
        }

        @Override
        public MockBuffer createInstanceBuffer(String label, long byteSize) {
            assertTrue(byteSize > 0 && byteSize <= Integer.MAX_VALUE);
            MockBuffer b = new MockBuffer(label, false, (int) byteSize);
            allBuffers.add(b);
            return b;
        }

        @Override
        public MockBuffer createUniformBuffer(String label, long byteSize) {
            assertTrue(byteSize > 0 && byteSize <= Integer.MAX_VALUE);
            MockBuffer b = new MockBuffer(label, true, (int) byteSize);
            allBuffers.add(b);
            return b;
        }

        @Override
        public void writeBuffer(
                MockBuffer buffer,
                long byteOffset,
                long byteLength,
                ParticleInstanceRingBuffer.BufferWriter writer
        ) {
            assertFalse(buffer.closed, "GPU use-after-free: write to closed buffer " + buffer.label);
            if (buffer.lastFence != null && buffer.lastFence.submitIndex > completedSubmitIndex) {
                fail("GPU write-after-read hazard: writing to in-flight buffer " + buffer.label
                        + " (fence submit=" + buffer.lastFence.submitIndex
                        + ", completed=" + completedSubmitIndex + ")");
            }
            assertTrue(byteOffset >= 0 && byteLength >= 0 && byteOffset + byteLength <= buffer.memory.capacity(),
                    "Buffer write out of bounds: offset=" + byteOffset + " len=" + byteLength + " cap=" + buffer.memory.capacity());
            ByteBuffer slice = buffer.memory.duplicate().order(ByteOrder.LITTLE_ENDIAN);
            slice.position((int) byteOffset);
            slice.limit((int) (byteOffset + byteLength));
            writer.write(slice.slice().order(ByteOrder.LITTLE_ENDIAN));
            buffer.lastUsedSubmitIndex = currentSubmitIndex;
            writtenSinceLastFence.add(buffer);
        }

        @Override
        public void closeBuffer(MockBuffer buffer) {
            assertFalse(buffer.closed, "Double-close of GPU buffer " + buffer.label);
            if (isInFlight(buffer)) {
                if (!allowDeferredDestroyOnClose) {
                    fail("GPU use-after-free: closing in-flight buffer during active render: " + buffer.label);
                }
                deferredDestroys++;
            }
            buffer.closed = true;
        }

        @Override
        public MockFence createFence() {
            MockFence f = new MockFence(currentSubmitIndex);
            allFences.add(f);
            for (MockBuffer b : writtenSinceLastFence) {
                b.lastFence = f;
            }
            writtenSinceLastFence.clear();
            return f;
        }

        @Override
        public boolean awaitFence(MockFence fence, long timeoutNanos) {
            assertFalse(fence.closed, "Awaiting already-closed fence");
            if (fence.submitIndex == currentSubmitIndex) {
                if (timeoutNanos == 0L) {
                    return false;
                }
                throw new IllegalStateException("Cannot wait on a fence for the current submit");
            }
            if (fence.submitIndex <= completedSubmitIndex) {
                return true;
            }
            if (timeoutNanos != 0L) {
                // Blocking wait on a previously submitted fence completes it
                completedSubmitIndex = Math.max(completedSubmitIndex, fence.submitIndex);
                return true;
            }
            return false;
        }

        @Override
        public void closeFence(MockFence fence) {
            assertFalse(fence.closed, "Double-close of fence");
            fence.closed = true;
        }
    }

    @Test
    void ringBufferWraparoundWithFramesInFlightHasZeroHazardsAndZeroLeaks() {
        SubmitAwareHazardBackend backend = new SubmitAwareHazardBackend(256);
        float[] basis = new float[]{1, 0, 0, 0, 1, 0, 1, 0, 0, 0, 1, 0};

        try (ParticleInstanceRingBuffer<MockBuffer, MockFence> ring = new ParticleInstanceRingBuffer<>(backend)) {
            assertEquals(256, ring.alignedCameraStride());

            // Simulate 30 frames with a 2-frame GPU pipeline latency (submit at end of each frame,
            // GPU completes 2 submits later).
            for (int frame = 0; frame < 30; frame++) {
                if (frame >= 2) {
                    backend.completeUpTo(frame - 2);
                }
                ring.beginFrame();

                // Camera basis deduplication within the same frame
                var cam1 = ring.uploadCameraBasis(basis);
                var cam2 = ring.uploadCameraBasis(basis);
                assertEquals(cam1, cam2, "Identical camera basis within same frame must deduplicate UBO slice");
                assertEquals(0L, cam1.byteOffset() % 256L, "UBO offset must respect minUniformOffsetAlignment");

                int count = 512 + (frame * 37);
                int[] words = makeTestInstances(count, frame * 10000);
                List<ParticleInstanceRingBuffer.InstanceChunk<MockBuffer>> chunks = new ArrayList<>();
                ring.uploadBucket(words, count, chunks);

                // Verify OIT 3-pass immutability: reading the chunks 3 times before endFrame() returns exact words
                for (int pass = 0; pass < 3; pass++) {
                    verifyChunksMatchWords(chunks, words, count);
                }

                ring.endFrame();
                backend.submitFrame();
            }
            // Normal 2-frame pipeline fits inside INITIAL_SLOTS=3 with 0 expansions and 0 ephemeral frames
            assertEquals(ParticleInstanceRingBuffer.INITIAL_SLOTS, ring.slotCount());
            assertEquals(0, ring.totalSlotExpansions());
            assertEquals(0, ring.totalEphemeralFrames());

            backend.completeAllSubmitted();
        }

        for (MockBuffer b : backend.allBuffers) {
            assertTrue(b.closed, "Leaked GPU buffer: " + b.label);
        }
        for (MockFence f : backend.allFences) {
            assertTrue(f.closed, "Leaked GPU fence");
        }
    }

    @Test
    void sevenOrMoreRendersInsideSingleSubmitUsesEphemeralOverflowWithoutThrowing() {
        // Models grabPanoramixScreenshot (6 renderLevel calls + 1 normal frame = 7+) or portal/mirror
        // mods where all renders occur before CommandEncoder.submit() advances currentSubmitIndex!
        SubmitAwareHazardBackend backend = new SubmitAwareHazardBackend(64);
        float[] basis = new float[]{1, 0, 0, 0, 1, 0, 1, 0, 0, 0, 1, 0};

        try (ParticleInstanceRingBuffer<MockBuffer, MockFence> ring = new ParticleInstanceRingBuffer<>(backend)) {
            List<List<ParticleInstanceRingBuffer.InstanceChunk<MockBuffer>>> allChunks = new ArrayList<>();
            List<int[]> allWords = new ArrayList<>();

            // 8 consecutive particle renders inside ONE single submit (currentSubmitIndex stays 0!)
            for (int pass = 0; pass < 8; pass++) {
                ring.beginFrame();
                var cam1 = ring.uploadCameraBasis(basis);
                var cam2 = ring.uploadCameraBasis(basis);
                assertEquals(cam1, cam2, "Camera UBO must deduplicate even in ephemeral overflow frames");

                int[] words = makeTestInstances(128, pass * 1000);
                List<ParticleInstanceRingBuffer.InstanceChunk<MockBuffer>> chunks = new ArrayList<>();
                ring.uploadBucket(words, 128, chunks);
                allChunks.add(chunks);
                allWords.add(words);
                ring.endFrame();
            }

            assertEquals(ParticleInstanceRingBuffer.MAX_SLOTS, ring.slotCount());
            assertEquals(ParticleInstanceRingBuffer.MAX_SLOTS - ParticleInstanceRingBuffer.INITIAL_SLOTS,
                    ring.totalSlotExpansions());
            assertEquals(2, ring.totalEphemeralFrames(),
                    "Passes 7 and 8 inside one submit must use ephemeral overflow rather than blocking");
            assertTrue(ring.pendingRetirementCount() >= 4,
                    "Ephemeral camera + instance buffers from passes 7-8 must remain pending until submit completes");

            // EVERY pass's GPU buffer contents must still be completely uncorrupted before submit!
            for (int pass = 0; pass < 8; pass++) {
                verifyChunksMatchWords(allChunks.get(pass), allWords.get(pass), 128);
            }

            // Now submit and complete the GPU batch; next frame reclaims all ephemeral buffers cleanly!
            long s = backend.submitFrame();
            backend.completeUpTo(s);

            ring.beginFrame();
            assertEquals(0, ring.pendingRetirementCount(), "Completed ephemeral overflow buffers must be reclaimed");
            ring.endFrame();
            long s2 = backend.submitFrame();
            backend.completeUpTo(s2);
        }

        for (MockBuffer b : backend.allBuffers) {
            assertTrue(b.closed, "Leaked GPU buffer: " + b.label);
        }
        for (MockFence f : backend.allFences) {
            assertTrue(f.closed, "Leaked GPU fence");
        }
    }

    @Test
    void closeWithOpenTouchedFrameAndCloseBeforeSubmitNeverThrowOrLeak() {
        // Case A: close() called while a touched frame is still open (mid-frame failure teardown)
        SubmitAwareHazardBackend backendOpen = new SubmitAwareHazardBackend(64);
        backendOpen.allowDeferredDestroyOnClose = true;
        ParticleInstanceRingBuffer<MockBuffer, MockFence> ringOpen = new ParticleInstanceRingBuffer<>(backendOpen);
        ringOpen.beginFrame();
        ringOpen.uploadCameraBasis(new float[]{1, 0, 0, 0, 1, 0, 1, 0, 0, 0, 1, 0});
        ringOpen.uploadBucket(makeTestInstances(64, 7), 64, new ArrayList<>());
        assertTrue(ringOpen.isFrameActive());
        assertDoesNotThrow(ringOpen::close, "close() with open touched frame must NEVER throw on current-submit fence");
        for (MockBuffer b : backendOpen.allBuffers) {
            assertTrue(b.closed, "Leaked buffer on mid-frame close: " + b.label);
        }
        for (MockFence f : backendOpen.allFences) {
            assertTrue(f.closed, "Leaked fence on mid-frame close");
        }

        // Case B: close() called after endFrame() (which created a current-submit fence) but BEFORE submit()
        SubmitAwareHazardBackend backendUnsubmitted = new SubmitAwareHazardBackend(64);
        backendUnsubmitted.allowDeferredDestroyOnClose = true;
        ParticleInstanceRingBuffer<MockBuffer, MockFence> ringUnsubmitted = new ParticleInstanceRingBuffer<>(backendUnsubmitted);
        ringUnsubmitted.beginFrame();
        ringUnsubmitted.uploadCameraBasis(new float[]{1, 0, 0, 0, 1, 0, 1, 0, 0, 0, 1, 0});
        ringUnsubmitted.uploadBucket(makeTestInstances(70_000, 9), 70_000, new ArrayList<>());
        ringUnsubmitted.endFrame();
        assertDoesNotThrow(ringUnsubmitted::close,
                "close() with unsignaled current-submit fence must NEVER throw IllegalStateException");
        assertTrue(backendUnsubmitted.deferredDestroys > 0, "Expected deferred close on in-flight buffers");
        for (MockBuffer b : backendUnsubmitted.allBuffers) {
            assertTrue(b.closed, "Leaked buffer on pre-submit close: " + b.label);
        }
        for (MockFence f : backendUnsubmitted.allFences) {
            assertTrue(f.closed, "Leaked fence on pre-submit close");
        }
    }

    @Test
    void overflowAbove65536ParticlesChunksCleanlyAndRetiresAfterFence() {
        SubmitAwareHazardBackend backend = new SubmitAwareHazardBackend(64);
        int hugeCount = 150_000; // > 2 x MAX_SLOT_PARTICLES (65536)
        int[] words = makeTestInstances(hugeCount, 42);

        try (ParticleInstanceRingBuffer<MockBuffer, MockFence> ring = new ParticleInstanceRingBuffer<>(backend)) {
            ring.beginFrame();
            List<ParticleInstanceRingBuffer.InstanceChunk<MockBuffer>> chunks = new ArrayList<>();
            ring.uploadBucket(words, hugeCount, chunks);

            assertTrue(chunks.size() >= 3, "Expected >= 3 chunks for 150,000 particles, got " + chunks.size());
            for (var chunk : chunks) {
                assertTrue(chunk.instanceCount() > 0 && chunk.instanceCount() <= ParticleInstanceRingBuffer.MAX_SLOT_PARTICLES,
                        "Chunk exceeded MAX_SLOT_PARTICLES: " + chunk.instanceCount());
                assertEquals((long) chunk.instanceCount() * InstancedParticleFormat.STRIDE_BYTES, chunk.byteLength());
            }
            verifyChunksMatchWords(chunks, words, hugeCount);
            ring.endFrame();
            long s0 = backend.submitFrame();

            assertTrue(ring.pendingRetirementCount() >= 2, "Overflow buffers must remain retired-pending while fence unsignaled");

            // Next frame BEFORE submit s0 completes: overflow buffers must NOT be closed yet
            ring.beginFrame();
            assertTrue(ring.pendingRetirementCount() >= 2);
            ring.endFrame();
            backend.submitFrame();

            // Complete all submits and begin next frame: all retired overflow buffers are reclaimed cleanly
            backend.completeUpTo(s0);
            ring.beginFrame();
            assertEquals(0, ring.pendingRetirementCount(), "Signaled overflow buffers must be reclaimed");
            ring.endFrame();
            backend.submitFrame();
            backend.completeAllSubmitted();
        }

        for (MockBuffer b : backend.allBuffers) {
            assertTrue(b.closed, "Leaked GPU buffer after overflow: " + b.label);
        }
        for (MockFence f : backend.allFences) {
            assertTrue(f.closed, "Leaked GPU fence after overflow");
        }
    }

    @Test
    void midFrameMultiBucketOverflowAndOrphanedFrameRecoveryAreSafe() {
        SubmitAwareHazardBackend backend = new SubmitAwareHazardBackend(64);
        int[] bucketA = makeTestInstances(3000, 100);
        int[] bucketB = makeTestInstances(3000, 5000);

        try (ParticleInstanceRingBuffer<MockBuffer, MockFence> ring = new ParticleInstanceRingBuffer<>(backend)) {
            ring.beginFrame();
            List<ParticleInstanceRingBuffer.InstanceChunk<MockBuffer>> chunksA = new ArrayList<>();
            List<ParticleInstanceRingBuffer.InstanceChunk<MockBuffer>> chunksB = new ArrayList<>();
            ring.uploadBucket(bucketA, 3000, chunksA);
            ring.uploadBucket(bucketB, 3000, chunksB);

            // Both buckets remain intact and non-overlapping
            verifyChunksMatchWords(chunksA, bucketA, 3000);
            verifyChunksMatchWords(chunksB, bucketB, 3000);

            // Simulate aborted frame (no endFrame() call before next beginFrame())
            ring.beginFrame();
            List<ParticleInstanceRingBuffer.InstanceChunk<MockBuffer>> chunksNext = new ArrayList<>();
            ring.uploadBucket(bucketA, 500, chunksNext);
            verifyChunksMatchWords(chunksNext, bucketA, 500);
            ring.endFrame();
            backend.submitFrame();
            backend.completeAllSubmitted();
        }

        for (MockBuffer b : backend.allBuffers) {
            assertTrue(b.closed);
        }
        for (MockFence f : backend.allFences) {
            assertTrue(f.closed);
        }
    }

    @Test
    void pipelineReloadStateMachineRecoversAfterFailedReloadAndNeverDropsFrameZero() {
        InstancedParticlePipelines.resetCompileStatus();
        try {
            Object cacheA = new Object();
            Object cacheB = new Object();
            Object cacheC = new Object();
            AtomicInteger probeCalls = new AtomicInteger();

            // Before first beginPrepare(), extraction is disabled (Frame 0 falls back safely to vanilla)
            assertFalse(InstancedParticlePipelines.isCompiledForCache(cacheA));

            // Initial startup verifies cacheA cleanly
            assertTrue(InstancedParticlePipelines.verifyForCache(cacheA, () -> {
                probeCalls.incrementAndGet();
                return true;
            }));
            assertTrue(InstancedParticlePipelines.isCompiledForCache(cacheA));
            assertEquals(1, probeCalls.get());

            // Subsequent frames on same cacheA do not re-probe
            assertTrue(InstancedParticlePipelines.verifyForCache(cacheA, () -> {
                probeCalls.incrementAndGet();
                return true;
            }));
            assertEquals(1, probeCalls.get());

            // F3+T swaps PipelineCache to broken pack cacheB:
            // BEFORE beginPrepare() runs, extraction immediately sees cache mismatch -> Frame 0 uses vanilla!
            assertFalse(InstancedParticlePipelines.isCompiledForCache(cacheB));
            // beginPrepare() probes cacheB once and latches disabled for cacheB
            assertFalse(InstancedParticlePipelines.verifyForCache(cacheB, () -> {
                probeCalls.incrementAndGet();
                return false;
            }));
            assertFalse(InstancedParticlePipelines.isCompiledForCache(cacheB));
            assertEquals(2, probeCalls.get());
            // Repeated frames on broken cacheB do not retry every frame
            assertFalse(InstancedParticlePipelines.verifyForCache(cacheB, () -> {
                probeCalls.incrementAndGet();
                return true;
            }));
            assertEquals(2, probeCalls.get());

            // User fixes pack and hits F3+T -> swaps PipelineCache to cacheC -> automatic recovery!
            assertFalse(InstancedParticlePipelines.isCompiledForCache(cacheC));
            assertTrue(InstancedParticlePipelines.verifyForCache(cacheC, () -> {
                probeCalls.incrementAndGet();
                return true;
            }));
            assertTrue(InstancedParticlePipelines.isCompiledForCache(cacheC));
            assertEquals(3, probeCalls.get());
        } finally {
            InstancedParticlePipelines.resetCompileStatus();
        }
    }

    @Test
    void translucentFallbackDrainPreservesExactVanillaInsertionOrderAndSparseFramesDrainCleanly() {
        SingleQuadParticle.Layer opaqueLayer = new SingleQuadParticle.Layer(false, null, null, null);
        SingleQuadParticle.Layer transLayer = new SingleQuadParticle.Layer(true, null, null, null);
        Quaternionf cam = new Quaternionf().rotationYXZ(0.45F, -0.3F, 0.1F);

        InstancedParticleBuckets buckets = new InstancedParticleBuckets();

        // Scenario 1: Interleaved translucent particles [inst0, inst1, FALLBACK2, inst3, FALLBACK4]
        // plus opaque instanced particles (which must NOT be drained by translucent fallback).
        List<Integer> vanillaOrder = new ArrayList<>();
        InstancedParticleBuckets.VanillaQuadSink sink =
                (layer, x, y, z, qx, qy, qz, qw, size, u0, u1, v0, v1, argb, light) -> {
                    assertSame(transLayer, layer);
                    vanillaOrder.add((int) x);
                    assertEquals(0.25F, size, 0.0F);
                    assertEquals(0xCC112233, argb);
                };

        assertTrue(buckets.tryAdd(opaqueLayer, cam, 100.0F, 0, 0, 0.25F, 0, 1, 0, 1, 0xFF445566, 0x00F000F0, 0, 0.0F));
        assertTrue(buckets.tryAdd(transLayer, cam, 0.0F, 1, 2, 0.25F, 0, 1, 0, 1, 0xCC112233, 0x00F000E0, 0, 0.0F));
        assertTrue(buckets.tryAdd(transLayer, cam, 1.0F, 1, 2, 0.25F, 0, 1, 0, 1, 0xCC112233, 0x00F000E0, 1, 0.5F));

        // Fallback particle #2 arrives in transLayer: drains 0 and 1 first, then fallback 2 appends!
        buckets.markTranslucentFallbackAndDrain(transLayer, sink);
        vanillaOrder.add(2);

        // Subsequent standard particle #3 in transLayer is rejected so it appends to vanilla directly!
        assertFalse(buckets.tryAdd(transLayer, cam, 3.0F, 1, 2, 0.25F, 0, 1, 0, 1, 0xCC112233, 0x00F000E0, 0, 0.0F));
        vanillaOrder.add(3);
        buckets.markTranslucentFallbackAndDrain(transLayer, sink);
        vanillaOrder.add(4);

        assertEquals(List.of(0, 1, 2, 3, 4), vanillaOrder,
                "Mixed translucent layer MUST preserve exact vanilla insertion order");
        assertEquals(1, buckets.totalParticles(), "Opaque particle must remain on the GPU-instanced path");
        assertEquals(1, buckets.layerCount());
        assertSame(opaqueLayer, buckets.layerAt(0));

        // Scenario 2: Sparse frame below MIN_INSTANCED_PARTICLES (1..7 particles) drains cleanly
        List<Float> sparseDrainedX = new ArrayList<>();
        assertTrue(buckets.totalParticles() < InstancedParticleBuckets.MIN_INSTANCED_PARTICLES);
        buckets.drainAll((layer, x, y, z, qx, qy, qz, qw, size, u0, u1, v0, v1, argb, light) -> sparseDrainedX.add(x));
        assertEquals(List.of(100.0F), sparseDrainedX);
        assertTrue(buckets.isEmpty());

        // Scenario 3: Multi-camera defensive guard rejects a second distinct camera orientation
        buckets.clear();
        Quaternionf cam2 = new Quaternionf().rotationYXZ(-1.2F, 0.4F, 0.0F);
        assertTrue(buckets.tryAdd(opaqueLayer, cam, 1.0F, 0, 0, 0.5F, 0, 1, 0, 1, 0xFFFFFFFF, 0x00F000F0, 0, 0.0F));
        assertFalse(buckets.tryAdd(opaqueLayer, cam2, 2.0F, 0, 0, 0.5F, 0, 1, 0, 1, 0xFFFFFFFF, 0x00F000F0, 0, 0.0F));

        // Scenario 4: Fallback-FIRST translucent layer taints layer before any standard particle arrives
        buckets.clear();
        buckets.markTranslucentFallbackAndDrain(transLayer, sink);
        assertFalse(buckets.tryAdd(transLayer, cam, 10.0F, 0, 0, 0.5F, 0, 1, 0, 1, 0xFFFFFFFF, 0x00F000F0, 0, 0.0F));
    }

    @Test
    void instancedParticleBucketsPreservesInterleavedOrderAndGrowsCleanly() {
        SingleQuadParticle.Layer layerA = new SingleQuadParticle.Layer(false, null, null, null);
        SingleQuadParticle.Layer layerB = new SingleQuadParticle.Layer(true, null, null, null);
        Quaternionf cam = new Quaternionf().rotationYXZ(0.4F, -0.2F, 0.0F);

        InstancedParticleBuckets buckets = new InstancedParticleBuckets();
        assertTrue(buckets.isEmpty());

        for (int i = 0; i < 600; i++) {
            SingleQuadParticle.Layer layer = (i % 3 == 0) ? layerA : layerB;
            int mode = (i & 1);
            buckets.add(layer, cam, i, i * 2.0F, -i, 0.25F, 0.0F, 1.0F, 0.0F, 1.0F,
                    0xFF000000 | i, 0x00F000F0, mode, (i % 7 == 0) ? 0.0F : 0.3F);
        }

        assertFalse(buckets.isEmpty());
        assertEquals(600, buckets.totalParticles());
        assertEquals(2, buckets.layerCount());
        assertTrue(buckets.hasCameraBasis());

        // Verify exact insertion order preserved inside layerB (including interleaved LOOKAT_XYZ / LOOKAT_Y)
        InstancedParticleBuckets.Bucket b = buckets.bucketAt(1);
        assertEquals(400, b.count());
        int expectedOrigIdx = 1;
        for (int k = 0; k < b.count(); k++) {
            while (expectedOrigIdx % 3 == 0) {
                expectedOrigIdx++;
            }
            int wordOff = k * InstancedParticleFormat.INTS_PER_INSTANCE;
            assertEquals((float) expectedOrigIdx, Float.intBitsToFloat(b.words()[wordOff]), 0.0F);
            assertEquals(expectedOrigIdx & 1, InstancedParticleFormat.unpackFacingMode(b.words()[wordOff + 9]));
            expectedOrigIdx++;
        }

        buckets.clear();
        assertTrue(buckets.isEmpty());
        assertEquals(0, buckets.totalParticles());
        assertEquals(0, buckets.layerCount());
    }

    // --- Custom particle subclass fallback tests ---

    private abstract static class StandardParticleStub extends SingleQuadParticle {
        StandardParticleStub(ClientLevel level, double x, double y, double z, TextureAtlasSprite sprite) {
            super(level, x, y, z, sprite);
        }

        @Override
        public float getQuadSize(float partialTick) {
            return this.quadSize * 1.5F;
        }

        @Override
        protected Layer getLayer() {
            return null;
        }
    }

    private abstract static class CustomExtractParticleStub extends SingleQuadParticle {
        CustomExtractParticleStub(ClientLevel level, double x, double y, double z, TextureAtlasSprite sprite) {
            super(level, x, y, z, sprite);
        }

        @Override
        public void extract(QuadParticleRenderState state, Camera camera, float partialTick) {}

        @Override
        protected Layer getLayer() {
            return null;
        }
    }

    private abstract static class GrandchildOfCustomExtractStub extends CustomExtractParticleStub {
        GrandchildOfCustomExtractStub(ClientLevel level, double x, double y, double z, TextureAtlasSprite sprite) {
            super(level, x, y, z, sprite);
        }
    }

    private abstract static class CustomRotatedQuad4Stub extends SingleQuadParticle {
        CustomRotatedQuad4Stub(ClientLevel level, double x, double y, double z, TextureAtlasSprite sprite) {
            super(level, x, y, z, sprite);
        }

        @Override
        protected void extractRotatedQuad(QuadParticleRenderState state, Camera camera, Quaternionf q, float pt) {}

        @Override
        protected Layer getLayer() {
            return null;
        }
    }

    private abstract static class CustomRotatedQuad6Stub extends SingleQuadParticle {
        CustomRotatedQuad6Stub(ClientLevel level, double x, double y, double z, TextureAtlasSprite sprite) {
            super(level, x, y, z, sprite);
        }

        @Override
        protected void extractRotatedQuad(QuadParticleRenderState state, Quaternionf q, float x, float y, float z, float pt) {}

        @Override
        protected Layer getLayer() {
            return null;
        }
    }

    @Test
    void customParticleSubclassesFacingModesAndPipelinesFallBackSeamlessly() {
        assertTrue(ParticleSubClassGuard.isStandardQuadSubclass(StandardParticleStub.class));
        assertFalse(ParticleSubClassGuard.isStandardQuadSubclass(CustomExtractParticleStub.class));
        assertFalse(ParticleSubClassGuard.isStandardQuadSubclass(GrandchildOfCustomExtractStub.class));
        assertFalse(ParticleSubClassGuard.isStandardQuadSubclass(CustomRotatedQuad4Stub.class));
        assertFalse(ParticleSubClassGuard.isStandardQuadSubclass(CustomRotatedQuad6Stub.class));
        assertFalse(ParticleSubClassGuard.isStandardQuadSubclass(Object.class));
        assertFalse(ParticleSubClassGuard.isStandardQuadSubclass(null));

        assertEquals(InstancedParticleFormat.FACING_LOOKAT_XYZ,
                ParticleSubClassGuard.classifyFacingMode(SingleQuadParticle.FacingCameraMode.LOOKAT_XYZ));
        assertEquals(InstancedParticleFormat.FACING_LOOKAT_Y,
                ParticleSubClassGuard.classifyFacingMode(SingleQuadParticle.FacingCameraMode.LOOKAT_Y));
        SingleQuadParticle.FacingCameraMode customMode = (q, cam, pt) -> q.identity();
        assertEquals(-1, ParticleSubClassGuard.classifyFacingMode(customMode));
        assertEquals(-1, ParticleSubClassGuard.classifyFacingMode(null));

        Object opaquePipe = new Object();
        Object transPipe = new Object();
        Object oitSet = new Object();
        Object customPipe = new Object();
        Object customOit = new Object();

        assertTrue(ParticleSubClassGuard.isStandardPipelinePair(false, opaquePipe, null, opaquePipe, transPipe, oitSet));
        assertFalse(ParticleSubClassGuard.isStandardPipelinePair(false, customPipe, null, opaquePipe, transPipe, oitSet));
        assertTrue(ParticleSubClassGuard.isStandardPipelinePair(true, transPipe, oitSet, opaquePipe, transPipe, oitSet));
        assertFalse(ParticleSubClassGuard.isStandardPipelinePair(true, transPipe, null, opaquePipe, transPipe, oitSet),
                "Custom translucent layer without standard OIT_PARTICLE set must fall back to vanilla");
        assertFalse(ParticleSubClassGuard.isStandardPipelinePair(true, customPipe, oitSet, opaquePipe, transPipe, oitSet));
        assertFalse(ParticleSubClassGuard.isStandardPipelinePair(true, transPipe, customOit, opaquePipe, transPipe, oitSet));
    }

    @Test
    void mixinPluginStandsDownForAsyncParticlesAndCoexistsWithParticleCore() {
        List<String> stage4aMixins = List.of(
                "org.aurora.borealium.mixin.particles.QuadParticleRenderStateInstancedMixin",
                "org.aurora.borealium.mixin.particles.SingleQuadParticleInstancedMixin",
                "org.aurora.borealium.mixin.particles.QuadParticleFeatureRendererInstancedMixin"
        );
        Set<String> none = Set.of();
        Set<String> withAsyncParticles = Set.of("asyncparticles");
        Set<String> withParticleCore = Set.of("particle_core");
        Set<String> withPolydium = Set.of("polydium");
        Set<String> withSgVulkanite = Set.of("sgvulkanite");

        for (String m : stage4aMixins) {
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(m, none::contains),
                    "Stage 4A mixin must apply standalone: " + m);
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(m, withParticleCore::contains),
                    "Stage 4A mixin must coexist cleanly with particle_core: " + m);
            assertFalse(BorealiumMixinPlugin.shouldApplyMixin(m, withAsyncParticles::contains),
                    "Stage 4A mixin must stand down when asyncparticles is loaded: " + m);
            assertFalse(BorealiumMixinPlugin.shouldApplyMixin(m, withPolydium::contains),
                    "Stage 4A mixin must stand down when polydium is loaded: " + m);
            assertFalse(BorealiumMixinPlugin.shouldApplyMixin(m, withSgVulkanite::contains),
                    "Stage 4A mixin must stand down when sgvulkanite is loaded: " + m);
        }

        // Verify ModCompatMatrix detects asyncparticles cleanly
        ModCompatMatrix matrix = ModCompatMatrix.detect(new ModCompatMatrix.ModProbe() {
            @Override
            public boolean isModLoaded(String modId) {
                return "asyncparticles".equals(modId) || "particle_core".equals(modId);
            }

            @Override
            public Optional<String> getModVersion(String modId) {
                return Optional.of("1.0.0");
            }
        }, () -> false);
        assertTrue(matrix.asyncParticlesDetected());
        assertTrue(matrix.particleCoreDetected());
        assertEquals(Boolean.TRUE, matrix.snapshotMap().get(ModCompatMatrix.MOD_ASYNC_PARTICLES));
    }

    private static int[] makeTestInstances(int count, int seed) {
        int[] words = new int[count * InstancedParticleFormat.INTS_PER_INSTANCE];
        for (int i = 0; i < count; i++) {
            int base = i * InstancedParticleFormat.INTS_PER_INSTANCE;
            InstancedParticleFormat.packToIntArray(
                    words, base,
                    (float) (seed + i), (float) (-i * 0.5), (float) (i * 0.25),
                    0.3F,
                    0.0F, 0.5F, 0.25F, 0.75F,
                    0xFF000000 | ((seed + i) & 0x00FFFFFF),
                    0x00F000E0,
                    i & 1,
                    (i % 5 == 0) ? 0.0F : 0.75F
            );
        }
        return words;
    }

    private static void verifyChunksMatchWords(
            List<ParticleInstanceRingBuffer.InstanceChunk<MockBuffer>> chunks,
            int[] expectedWords,
            int expectedTotalCount
    ) {
        int verifiedInstances = 0;
        for (var chunk : chunks) {
            ByteBuffer mem = chunk.buffer().memory;
            int bytePos = (int) chunk.byteOffset();
            for (int i = 0; i < chunk.instanceCount(); i++) {
                int wordBase = (verifiedInstances + i) * InstancedParticleFormat.INTS_PER_INSTANCE;
                for (int w = 0; w < InstancedParticleFormat.INTS_PER_INSTANCE; w++) {
                    int actual = mem.getInt(bytePos + (i * InstancedParticleFormat.STRIDE_BYTES) + (w * 4));
                    assertEquals(expectedWords[wordBase + w], actual,
                            "Instance " + (verifiedInstances + i) + " word " + w + " mismatch");
                }
            }
            verifiedInstances += chunk.instanceCount();
        }
        assertEquals(expectedTotalCount, verifiedInstances, "Total chunk instance count mismatch");
    }
}
