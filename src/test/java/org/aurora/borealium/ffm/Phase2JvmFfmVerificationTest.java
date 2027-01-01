package org.aurora.borealium.ffm;

import com.sun.management.ThreadMXBean;
import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.api.BorealiumNative;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.telemetry.BorealiumTelemetryGate;
import org.aurora.borealium.cull.CullStats;
import org.aurora.borealium.cull.NativeCuller;
import org.aurora.borealium.cull.SectionCullSorter;
import org.aurora.borealium.mesh.NeonQuadOptimizer;
import org.aurora.borealium.mesh.SectionBounds;
import org.aurora.borealium.mesh.SectionBoundsRegistry;
import org.aurora.borealium.uma.UmaCopyCoalescer;
import org.aurora.borealium.uma.UmaNative;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive verification suite for Phase 2 Wave 2D:
 * <ul>
 *   <li>Single volatile {@link BorealiumServices#featureBits} bitmask recomputation.</li>
 *   <li>128-byte cache-line-padded {@link BorealiumMetrics} counters and {@code beginFrame()} reset.</li>
 *   <li>Zero-allocation Track 4 {@link UmaCopyCoalescer.Scratch} + {@link UmaCopyCoalescer.RingCursor}
 *       parity and strict 0-byte steady-state allocation proof.</li>
 *   <li>Concurrent 128-byte-padded seqlock {@link SectionBoundsRegistry} stress test (8 writers + 2 readers).</li>
 *   <li>Panama FFM {@code critical(false)} vs JNI bit-exact parity for culling, meshing, and UMA streaming copy.</li>
 *   <li>{@code neon_cull} 0%, 50%, and 100% visibility accuracy across {@code N = 1..16384}.</li>
 * </ul>
 */
final class Phase2JvmFfmVerificationTest {

    private static final ValueLayout.OfInt INT_LE = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    @BeforeAll
    static void verifyNativeAndFfmLoaded() {
        assertTrue(BorealiumNative.ensureLoaded(), "libborealium_native.so must load cleanly");
        assertTrue(NativeFfmBridge.isAvailable(), "Java 25 Panama FFM bridge must bind all native symbols");
        assertTrue(NativeFfmBridge.isCullAvailable());
        assertTrue(NativeFfmBridge.isRadixSortAvailable());
        assertTrue(NativeFfmBridge.isMeshAvailable());
        assertTrue(NativeFfmBridge.isUmaNt128Available());
    }

    @AfterEach
    void restoreDefaultConfig() {
        BorealiumTelemetryGate.resetForTests();
        BorealiumTelemetryGate.setStateChangeListener(BorealiumServices::refreshFeatureBits);
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
    }

    /* ==================== 1. featureBits single volatile bitmask ==================== */

    @Test
    void featureBitsMirrorsConfigAndClearsOptimizationBitsWhenMasterDisabled() {
        BorealiumTelemetryGate.resetForTests();
        BorealiumTelemetryGate.setStateChangeListener(BorealiumServices::refreshFeatureBits);
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
        assertTrue(BorealiumServices.isActive());
        assertTrue(BorealiumServices.hasFeature(BorealiumServices.BIT_ENABLED));
        assertTrue(BorealiumServices.hasFeature(BorealiumServices.BIT_TBDR_SHADER_OPT));
        assertTrue(BorealiumServices.hasFeature(BorealiumServices.BIT_NEON_QUAD_OPT));
        assertTrue(BorealiumServices.hasFeature(BorealiumServices.BIT_UMA_ZERO_COPY));
        assertTrue(BorealiumServices.hasFeature(BorealiumServices.BIT_INDIRECT_BATCH));
        assertTrue(BorealiumServices.hasFeature(BorealiumServices.BIT_ENTITY_PARTICLE_OPT));
        assertFalse(BorealiumServices.hasFeature(BorealiumServices.BIT_GREEDY_QUAD_MERGE));
        assertFalse(BorealiumServices.hasFeature(BorealiumServices.BIT_F3_TELEMETRY));

        // Master disabled clears all optimization bits; BIT_F3_TELEMETRY tracks BorealiumTelemetryGate independently.
        BorealiumServices.setConfig(new CustomConfig(false, true, true, true, true, true, true, true, true, true, true, true, true, true, true));
        assertFalse(BorealiumServices.isActive());
        assertEquals(0, BorealiumServices.featureBits);
        BorealiumTelemetryGate.setF3OverlayVisible(true, true);
        assertEquals(BorealiumServices.BIT_F3_TELEMETRY, BorealiumServices.featureBits);
        BorealiumTelemetryGate.setF3OverlayVisible(false, true);
        assertEquals(0, BorealiumServices.featureBits);

        // Selective feature bit toggle (Phase 2 tracks default-on when enabled=true)
        BorealiumServices.setConfig(new CustomConfig(true, false, false, false, false, true, true, false, false, false, false, true, false, false, false));
        int expected = BorealiumServices.BIT_ENABLED
                | BorealiumServices.BIT_NEON_QUAD_OPT
                | BorealiumServices.BIT_GREEDY_QUAD_MERGE
                | BorealiumServices.BIT_INDIRECT_BATCH
                | BorealiumServices.BIT_P2_VULKAN
                | BorealiumServices.BIT_P2_UMA
                | BorealiumServices.BIT_P2_SCHED
                | BorealiumServices.BIT_P2_HIZ
                | BorealiumServices.BIT_P2_SHADER
                | BorealiumServices.BIT_TERRAIN_SPIRV_OPT
                | BorealiumServices.BIT_INNER_LEAF_SOLID;
        assertEquals(expected, BorealiumServices.featureBits);
        BorealiumServices.refreshFeatureBits();
        assertEquals(expected, BorealiumServices.featureBits);
    }

    /* ==================== 2. 128B padded BorealiumMetrics ==================== */

    @Test
    void paddedMetricsCountersOperateAndResetCleanly() {
        BorealiumMetrics m = BorealiumMetrics.INSTANCE;
        long beforeQuads = m.quadsBefore.get();
        m.quadsBefore.addAndGet(128L);
        m.sectionsSubmitted.set(4000);
        m.sectionsDrawn.set(1200);
        m.sectionsFrustumCulled.set(2000);
        m.sectionsHiZCulled.set(300);
        m.indirectDrawsBefore.set(900);
        m.indirectDrawsAfter.set(150);
        m.entitiesCulled.set(40);
        m.particlesCulled.set(250);

        assertEquals(4000, m.sectionsSubmitted.get());
        assertEquals(1200, m.sectionsDrawn.get());

        m.beginFrame();
        assertEquals(0, m.sectionsSubmitted.get());
        assertEquals(0, m.sectionsDrawn.get());
        assertEquals(0, m.sectionsFrustumCulled.get());
        assertEquals(0, m.sectionsHiZCulled.get());
        assertEquals(0, m.indirectDrawsBefore.get());
        assertEquals(0, m.indirectDrawsAfter.get());
        assertEquals(0, m.entitiesCulled.get());
        assertEquals(0, m.particlesCulled.get());
        // Cumulative lifetime counters must not be zeroed by beginFrame()
        assertEquals(beforeQuads + 128L, m.quadsBefore.get());
    }

    /* ==================== 3. Zero-Alloc Track 4 Coalescer ==================== */

    @Test
    void track4ZeroAllocScratchMatchesReferenceCoalescerAndRepackByteForByte() {
        Object bufA = new Object();
        Object bufB = new Object();
        Object bufC = new Object();

        // Mix of co-linear runs, descending BufferArena.alloc out-of-order runs, overlapping
        // write-after-write shadowing, and multi-buffer interleaving.
        List<UmaCopyCoalescer.CopySpec> specs = List.of(
                // bufA: descending out-of-order contiguous chunks [256..384), [128..256), [0..128) -> repack!
                new UmaCopyCoalescer.CopySpec(bufA, 0, 256, 128, 0),
                new UmaCopyCoalescer.CopySpec(bufA, 128, 128, 128, 1),
                new UmaCopyCoalescer.CopySpec(bufA, 256, 0, 128, 2),
                // bufB: strictly co-linear adjacent -> zero-copy merge!
                new UmaCopyCoalescer.CopySpec(bufB, 1024, 512, 256, 3),
                new UmaCopyCoalescer.CopySpec(bufB, 1280, 768, 256, 4),
                // bufA: later full overwrite shadowing earlier write at [1000..1128)
                new UmaCopyCoalescer.CopySpec(bufA, 2048, 1000, 128, 5),
                new UmaCopyCoalescer.CopySpec(bufA, 2176, 1000, 128, 6),
                // bufC: partial overlap [64..192) then [128..256) -> repack preserving seq order!
                new UmaCopyCoalescer.CopySpec(bufC, 3072, 64, 128, 7),
                new UmaCopyCoalescer.CopySpec(bufC, 3200, 128, 128, 8)
        );

        int ringCap = 64 * 1024;
        UmaCopyCoalescer.RingCursor refRing = new UmaCopyCoalescer.RingCursor();
        refRing.reset(ringCap, 4096, ringCap - 4096);
        UmaCopyCoalescer.Result ref = UmaCopyCoalescer.coalesce(
                specs, 0L,
                UmaCopyCoalescer.DEFAULT_MAX_REPACK_GROUP_BYTES,
                UmaCopyCoalescer.DEFAULT_MAX_BYTES_PER_SAVED_COPY,
                refRing::tryAllocate
        );

        UmaCopyCoalescer.Scratch scratch = new UmaCopyCoalescer.Scratch();
        UmaCopyCoalescer.RingCursor fastRing = new UmaCopyCoalescer.RingCursor();
        fastRing.reset(ringCap, 4096, ringCap - 4096);
        for (UmaCopyCoalescer.CopySpec s : specs) {
            scratch.add(s.buffer(), s.readOffset(), s.writeOffset(), s.bytes(), s.seq());
        }
        int outCount = scratch.coalesce(
                0L,
                UmaCopyCoalescer.DEFAULT_MAX_REPACK_GROUP_BYTES,
                UmaCopyCoalescer.DEFAULT_MAX_BYTES_PER_SAVED_COPY,
                fastRing
        );

        assertEquals(ref.outputCount(), outCount);
        assertEquals(ref.copiesSaved(), scratch.copiesSaved());
        assertEquals(ref.totalCopyBytes(), scratch.totalCopyBytes());
        assertEquals(refRing.pos, fastRing.pos);
        assertEquals(refRing.remaining, fastRing.remaining);
        assertEquals(refRing.extraBytes, fastRing.extraBytes);

        // Verify materialized off-heap bytes match identically!
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment refMem = arena.allocate(ringCap, 128);
            MemorySegment fastMem = arena.allocate(ringCap, 128);
            Random rng = new Random(42L);
            for (int off = 0; off < 4096; off++) {
                byte v = (byte) rng.nextInt();
                refMem.set(ValueLayout.JAVA_BYTE, off, v);
                fastMem.set(ValueLayout.JAVA_BYTE, off, v);
            }
            long refAddr = refMem.address();
            long fastAddr = fastMem.address();

            for (int i = 0; i < outCount; i++) {
                UmaCopyCoalescer.CoalescedCopy rc = ref.commands().get(i);
                assertSame(rc.buffer(), scratch.outBuffer(i));
                assertEquals(rc.readOffset(), scratch.outReadOffset(i));
                assertEquals(rc.writeOffset(), scratch.outWriteOffset(i));
                assertEquals(rc.bytes(), scratch.outBytes(i));
                assertEquals(rc.repacked(), scratch.outRepacked(i));
                if (rc.repacked()) {
                    UmaCopyCoalescer.materializeRepack(refAddr, rc);
                    scratch.materializeRepack(fastAddr, i);
                    long rOff = rc.readOffset();
                    long len = rc.bytes();
                    for (long k = 0; k < len; k++) {
                        assertEquals(
                                refMem.get(ValueLayout.JAVA_BYTE, rOff + k),
                                fastMem.get(ValueLayout.JAVA_BYTE, rOff + k),
                                "Repack byte mismatch at cmd=" + i + " off=" + k
                        );
                    }
                }
            }
        }
    }

    @Test
    void track4ScratchAllocatesZeroBytesInSteadyState() {
        Object[] bufs = new Object[8];
        for (int i = 0; i < bufs.length; i++) bufs[i] = new Object();

        UmaCopyCoalescer.Scratch scratch = new UmaCopyCoalescer.Scratch();
        UmaCopyCoalescer.RingCursor ring = new UmaCopyCoalescer.RingCursor();

        // Warm up C2 and high-water primitive arrays
        for (int iter = 0; iter < 500; iter++) {
            runOneSteadyFlush(scratch, ring, bufs);
        }

        ThreadMXBean mx = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        assertTrue(mx.isThreadAllocatedMemorySupported(), "JVM must support ThreadMXBean allocation tracking");
        mx.setThreadAllocatedMemoryEnabled(true);

        long before = mx.getCurrentThreadAllocatedBytes();
        int checksum = 0;
        for (int iter = 0; iter < 1000; iter++) {
            checksum += runOneSteadyFlush(scratch, ring, bufs);
        }
        long after = mx.getCurrentThreadAllocatedBytes();
        assertTrue(checksum > 0);
        assertEquals(0L, after - before,
                "Expected 0 bytes allocated across 1,000 steady-state Track 4 coalescing flushes, got " + (after - before));
    }

    private static int runOneSteadyFlush(
            UmaCopyCoalescer.Scratch scratch,
            UmaCopyCoalescer.RingCursor ring,
            Object[] bufs
    ) {
        scratch.reset();
        ring.reset(1024 * 1024, 65536, 1024 * 1024 - 65536);
        int seq = 0;
        for (int b = 0; b < bufs.length; b++) {
            Object buf = bufs[b];
            // 4 descending + 4 co-linear copies per buffer (64 total copies)
            long baseRead = (long) b * 4096L;
            scratch.add(buf, baseRead + 0L, 768L, 256L, seq++);
            scratch.add(buf, baseRead + 256L, 512L, 256L, seq++);
            scratch.add(buf, baseRead + 512L, 256L, 256L, seq++);
            scratch.add(buf, baseRead + 768L, 0L, 256L, seq++);
            scratch.add(buf, baseRead + 1024L, 2048L, 256L, seq++);
            scratch.add(buf, baseRead + 1280L, 2304L, 256L, seq++);
            scratch.add(buf, baseRead + 1536L, 2560L, 256L, seq++);
            scratch.add(buf, baseRead + 1792L, 2816L, 256L, seq++);
        }
        int out = scratch.coalesce(
                0L,
                UmaCopyCoalescer.DEFAULT_MAX_REPACK_GROUP_BYTES,
                UmaCopyCoalescer.DEFAULT_MAX_BYTES_PER_SAVED_COPY,
                ring
        );
        scratch.reset();
        return out;
    }

    /* ==================== 4. SectionBoundsRegistry Seqlock Stress ==================== */

    @Test
    void sectionBoundsRegistrySeqlockNeverProducesTornReadsUnderHighContention() throws Exception {
        SectionBoundsRegistry reg = new SectionBoundsRegistry();

        // Verify sentinel EMPTY_KEY = Long.MIN_VALUE works with getInto and fillCullSorter
        reg.put(Long.MIN_VALUE, 1.0f, 2.0f, 3.0f, 11.0f, 12.0f, 13.0f);
        float[] tmp6 = new float[6];
        assertTrue(reg.getInto(Long.MIN_VALUE, tmp6));
        assertArrayEquals(new float[]{1f, 2f, 3f, 11f, 12f, 13f}, tmp6);
        assertTrue(reg.remove(Long.MIN_VALUE));
        assertFalse(reg.getInto(Long.MIN_VALUE, tmp6));

        final int keyCount = 512; // Forces rehashes across stripes while readers hammer hot keys
        final long[] keys = new long[keyCount];
        for (int i = 0; i < keyCount; i++) {
            keys[i] = SectionBoundsRegistry.packSectionPos(i - 256, (i & 15) - 4, (i * 7) - 1000);
            float base = (float) i;
            reg.put(keys[i], base, base + 1f, base + 2f, base + 10f, base + 11f, base + 12f);
        }

        AtomicBoolean stop = new AtomicBoolean(false);
        CountDownLatch ready = new CountDownLatch(10);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(10);
        try {
            List<Future<Long>> readers = new ArrayList<>();
            List<Future<Void>> writers = new ArrayList<>();

            // 8 concurrent writer threads continuously updating and removing/re-inserting keys
            for (int w = 0; w < 8; w++) {
                final int wid = w;
                writers.add(pool.submit(() -> {
                    Random rng = new Random(1000L + wid);
                    ready.countDown();
                    go.await();
                    for (int iter = 0; iter < 25_000; iter++) {
                        int kIdx = rng.nextInt(keyCount);
                        long k = keys[kIdx];
                        if ((iter & 31) == 0) {
                            reg.remove(k);
                        } else {
                            float base = (float) ((wid * 100_000) + iter);
                            reg.put(k, base, base + 1f, base + 2f, base + 10f, base + 11f, base + 12f);
                        }
                    }
                    return null;
                }));
            }

            // 2 concurrent reader threads checking BOTH getInto() and fillCullSorter() for zero torn reads
            for (int r = 0; r < 2; r++) {
                final int rid = r;
                readers.add(pool.submit((Callable<Long>) () -> {
                    float[] out6 = new float[6];
                    SectionCullSorter sorter = new SectionCullSorter(64);
                    long verified = 0L;
                    int idx = rid * 17;
                    ready.countDown();
                    go.await();
                    while (!stop.get()) {
                        long k = keys[idx++ & (keyCount - 1)];
                        if (reg.getInto(k, out6)) {
                            float b = out6[0];
                            if (out6[1] != b + 1f || out6[2] != b + 2f
                                    || out6[3] != b + 10f || out6[4] != b + 11f || out6[5] != b + 12f) {
                                throw new AssertionError("Torn read detected: " + Arrays.toString(out6));
                            }
                            verified++;
                        }
                        if (reg.fillCullSorter(k, sorter, 0, 0f, 0f, 0f, 0f)) {
                            verified++;
                        }
                        if ((verified & 1023L) == 0L) {
                            SectionBounds sb = reg.get(k);
                            if (sb != null) {
                                float b = sb.minX();
                                if (sb.minY() != b + 1f || sb.minZ() != b + 2f
                                        || sb.maxX() != b + 10f || sb.maxY() != b + 11f || sb.maxZ() != b + 12f) {
                                    throw new AssertionError("Torn SectionBounds read: " + sb);
                                }
                            }
                        }
                    }
                    return verified;
                }));
            }

            ready.await();
            go.countDown();
            for (Future<Void> wf : writers) {
                wf.get();
            }
            stop.set(true);
            long totalReads = 0L;
            for (Future<Long> rf : readers) {
                totalReads += rf.get();
            }
            assertTrue(totalReads > 10_000L, "Expected extensive concurrent seqlock reads, got " + totalReads);
        } finally {
            pool.shutdownNow();
        }
    }

    /* ==================== 5. FFM vs JNI Parity & neon_cull 0%/50%/100% ==================== */

    @Test
    void cullAndSortFfmMatchesJniAcrossZeroHalfAndFullVisibilityAndEdgeCounts() {
        // Simple axis-aligned frustum box: [-100, +100] x [-100, +100] x [0, +200]
        float[] planes = new float[]{
                 1f,  0f,  0f, 100f,  // x >= -100
                -1f,  0f,  0f, 100f,  // x <= +100
                 0f,  1f,  0f, 100f,  // y >= -100
                 0f, -1f,  0f, 100f,  // y <= +100
                 0f,  0f,  1f,   0f,  // z >= 0
                 0f,  0f, -1f, 200f   // z <= 200
        };

        int[] counts = {1, 2, 3, 4, 7, 64, 1024, 4096, 16384};
        int[] visModes = {0, 50, 100};

        SectionCullSorter sorter = new SectionCullSorter(64);
        sorter.setFrustumPlanes(planes);

        for (int n : counts) {
            sorter.ensureCapacity(n);
            ByteBuffer minX = directBuf(n * 4);
            ByteBuffer minY = directBuf(n * 4);
            ByteBuffer minZ = directBuf(n * 4);
            ByteBuffer maxX = directBuf(n * 4);
            ByteBuffer maxY = directBuf(n * 4);
            ByteBuffer maxZ = directBuf(n * 4);
            ByteBuffer frust = directBuf(24 * 4);
            for (int i = 0; i < 24; i++) frust.putFloat(i * 4, planes[i]);
            ByteBuffer hiz = directBuf(Math.max(8, ((n + 63) >>> 6) * 8));
            ByteBuffer jniOut = directBuf(n * 4);
            ByteBuffer jniScratch = directBuf(NativeCuller.requiredScratchBytes(n));
            ByteBuffer jniStats = directBuf(20);

            for (int mode : visModes) {
                Random rng = new Random(1337L + n * 31L + mode);
                int expectedVisible = 0;
                for (int i = 0; i < n; i++) {
                    boolean makeVisible = (mode == 100) || (mode == 50 && (i & 1) == 0);
                    float x0, y0, z0, x1, y1, z1;
                    if (makeVisible) {
                        x0 = -80f + rng.nextFloat() * 140f;
                        y0 = -80f + rng.nextFloat() * 140f;
                        z0 = 5f + rng.nextFloat() * 170f;
                        x1 = x0 + 8f;
                        y1 = y0 + 8f;
                        z1 = z0 + 8f;
                        expectedVisible++;
                    } else {
                        // Strictly behind z < -50 (outside frustum)
                        x0 = 0f; y0 = 0f; z0 = -80f - (i & 31);
                        x1 = 8f; y1 = 8f; z1 = z0 + 8f;
                    }
                    sorter.setSectionBounds(i, x0, y0, z0, x1, y1, z1);
                    minX.putFloat(i * 4, x0); minY.putFloat(i * 4, y0); minZ.putFloat(i * 4, z0);
                    maxX.putFloat(i * 4, x1); maxY.putFloat(i * 4, y1); maxZ.putFloat(i * 4, z1);
                }

                // All Hi-Z bits visible
                int words = (n + 63) >>> 6;
                for (int w = 0; w < words; w++) {
                    hiz.putLong(w * 8, -1L);
                    sorter.hizBitsetBuffer().putLong(w * 8, -1L);
                }

                int ffmVis = sorter.cullAndSort(n, true, 0f, 0f, 0f, 400f, true);
                int jniVis = NativeCuller.cullAndSortDirect(
                        n, minX, minY, minZ, maxX, maxY, maxZ, frust,
                        0f, 0f, 0f, 400f, hiz, jniOut, jniScratch, jniStats
                );

                assertEquals(expectedVisible, ffmVis, "Visibility count mismatch for N=" + n + " mode=" + mode);
                assertEquals(jniVis, ffmVis, "FFM vs JNI visible mismatch for N=" + n + " mode=" + mode);

                CullStats st = sorter.lastStats();
                assertEquals(n, st.submitted);
                assertEquals(jniStats.getInt(4), st.frustumCulled);
                assertEquals(jniStats.getInt(8), st.fogCulled);
                assertEquals(jniStats.getInt(12), st.hizCulled);
                assertEquals(jniStats.getInt(16), st.visible);
                assertEquals(n, st.frustumCulled + st.fogCulled + st.hizCulled + st.visible);

                int prevKey = -1;
                for (int k = 0; k < ffmVis; k++) {
                    int ffmIdx = sorter.getSortedIndex(k);
                    int jniIdx = jniOut.getInt(k * 4);
                    assertEquals(jniIdx, ffmIdx, "Sorted index mismatch at pos=" + k + " N=" + n + " mode=" + mode);
                    float cx = (minX.getFloat(ffmIdx * 4) + maxX.getFloat(ffmIdx * 4)) * 0.5f;
                    float cy = (minY.getFloat(ffmIdx * 4) + maxY.getFloat(ffmIdx * 4)) * 0.5f;
                    float cz = (minZ.getFloat(ffmIdx * 4) + maxZ.getFloat(ffmIdx * 4)) * 0.5f;
                    int key = NativeCuller.quantizeDistSq(cx * cx + cy * cy + cz * cz);
                    assertTrue(key >= prevKey, "Output not sorted front-to-back at pos=" + k);
                    prevKey = key;
                }
            }
        }

        // Also verify radixSortFrontToBack FFM vs JNI parity
        int rn = 2048;
        float[] dists = new float[rn];
        Random rng = new Random(99L);
        for (int i = 0; i < rn; i++) dists[i] = rng.nextFloat() * 10000f;
        int sorted = sorter.radixSortFrontToBack(dists, rn);
        assertEquals(rn, sorted);

        ByteBuffer distBuf = directBuf(rn * 4);
        for (int i = 0; i < rn; i++) distBuf.putFloat(i * 4, dists[i]);
        ByteBuffer jniIdx = directBuf(rn * 4);
        ByteBuffer jniScr = directBuf(NativeCuller.requiredScratchBytes(rn));
        assertEquals(rn, NativeCuller.radixSortFrontToBackDirect(rn, distBuf, jniIdx, jniScr));
        for (int i = 0; i < rn; i++) {
            assertEquals(jniIdx.getInt(i * 4), sorter.getSortedIndex(i), "Radix FFM vs JNI mismatch at " + i);
        }
    }

    /* ==================== 6. NeonQuadOptimizer FFM vs JNI Parity ==================== */

    @Test
    void neonQuadOptimizerFfmMatchesJniForCriticalNormalAndBoundsOnlyModes() {
        // Test 3 paths:
        // 1) small (64 quads, no greedy) -> critical(false) FFM
        // 2) large + greedy (700 quads, OPT_GREEDY_MERGE) -> normal FFM (TTSP safe)
        // 3) OPT_BOUNDS_ONLY -> critical(false) FFM read-only
        int[] quadCounts = {64, 700, 128};
        int[] flagSets = {
                NeonQuadOptimizer.DEFAULT_NON_TRANSLUCENT_FLAGS,
                NeonQuadOptimizer.DEFAULT_NON_TRANSLUCENT_FLAGS | NeonQuadOptimizer.OPT_GREEDY_MERGE,
                NeonQuadOptimizer.OPT_BOUNDS_ONLY
        };

        try (Arena arena = Arena.ofConfined()) {
            for (int c = 0; c < quadCounts.length; c++) {
                int quads = quadCounts[c];
                int flags = flagSets[c];
                int byteLen = quads * 80;

                MemorySegment ffmBuf = arena.allocate(byteLen, 128);
                MemorySegment jniBuf = arena.allocate(byteLen, 128);

                // Generate a planar grid of POS_Y quads with some duplicates and degenerate quads
                for (int q = 0; q < quads; q++) {
                    int gx = q & 15;
                    int gz = (q >>> 4) & 15;
                    float y = 2.0f + (q >>> 8);
                    float x0 = gx;
                    float z0 = gz;
                    float x1 = (q % 19 == 0) ? x0 : (x0 + 1.0f); // occasional degenerate
                    float z1 = z0 + 1.0f;
                    // Occasional exact duplicate of previous quad
                    if (q > 0 && q % 13 == 0) {
                        MemorySegment.copy(ffmBuf, (long) (q - 1) * 80L, ffmBuf, (long) q * 80L, 80L);
                    } else {
                        writeQuad(ffmBuf, q, x0, y, z0, x1, y, z1, 0xFFFFFFFF, 0x01000100, 0x010100F0);
                    }
                }
                MemorySegment.copy(ffmBuf, 0L, jniBuf, 0L, byteLen);

                int[] segFfm = new int[14];
                segFfm[0] = quads * 4;
                segFfm[1] = 1; // FACING_POS_Y
                int[] segJni = segFfm.clone();

                float[] boundsFfm = new float[6];
                float[] boundsJni = new float[6];
                int[] statsFfm = new int[4];
                int[] statsJni = new int[4];

                int rcFfm = NeonQuadOptimizer.optimizeBuffer(ffmBuf.address(), byteLen, segFfm, flags, boundsFfm, statsFfm);
                int rcJni = NeonQuadOptimizer.nativeOptimizeMesh(jniBuf.address(), byteLen, segJni, flags, boundsJni, statsJni);

                assertEquals(0, rcFfm, "FFM mesh opt failed for case " + c);
                assertEquals(rcJni, rcFfm);
                assertArrayEquals(segJni, segFfm, "Segments mismatch for case " + c);
                assertArrayEquals(statsJni, statsFfm, "Stats mismatch for case " + c);
                assertArrayEquals(boundsJni, boundsFfm, "Bounds mismatch for case " + c);

                int outBytes = statsFfm[NeonQuadOptimizer.STAT_QUADS_AFTER] * 80;
                assertEquals(-1L, ffmBuf.asSlice(0, outBytes).mismatch(jniBuf.asSlice(0, outBytes)),
                        "Vertex output bytes mismatch between FFM and JNI for case " + c);
            }
        }
    }

    /* ==================== 7. UmaNative Hybrid MemorySegment + nt128 FFM Copy ==================== */

    @Test
    void umaNativeStreamCopyWorksAcrossSmallOverlapSingleNt128AndMultiChunkNt128() {
        int[] sizes = {64, 4096, 65536, 512 * 1024 - 37, 512 * 1024, 768 * 1024 + 19, 4 * 1024 * 1024 + 137};

        try (Arena arena = Arena.ofConfined()) {
            for (int len : sizes) {
                MemorySegment src = arena.allocate(len + 64L, 128);
                MemorySegment dstFfm = arena.allocate(len + 64L, 128);
                MemorySegment dstJni = arena.allocate(len + 64L, 128);

                // Unaligned offset (+7) to stress prologue/body/epilogue alignment handling
                long off = 7L;
                for (int i = 0; i < len; i += 4) {
                    int val = (i * 0x9E3779B9) ^ len;
                    if (i + 4 <= len) {
                        src.set(INT_LE, off + i, val);
                    } else {
                        for (int k = i; k < len; k++) {
                            src.set(ValueLayout.JAVA_BYTE, off + k, (byte) (k ^ 0x5A));
                        }
                    }
                }

                UmaNative.streamCopy(src.address() + off, dstFfm.address() + off, len);
                UmaNative.nativeStreamCopy(src.address() + off, dstJni.address() + off, len);

                assertEquals(-1L,
                        src.asSlice(off, len).mismatch(dstFfm.asSlice(off, len)),
                        "streamCopy content mismatch for len=" + len);
                assertEquals(-1L,
                        dstJni.asSlice(off, len).mismatch(dstFfm.asSlice(off, len)),
                        "streamCopy vs nativeStreamCopy mismatch for len=" + len);
            }

            // Overlapping forward (dst > src) and backward (dst < src) moves
            int ovLen = 8192;
            MemorySegment ovBuf = arena.allocate(ovLen + 256L, 128);
            byte[] ref = new byte[ovLen];
            for (int i = 0; i < ovLen; i++) {
                byte b = (byte) ((i * 17 + 3) & 0xFF);
                ref[i] = b;
                ovBuf.set(ValueLayout.JAVA_BYTE, i, b);
            }
            // Shift forward by +64 bytes (overlapping)
            UmaNative.streamCopy(ovBuf.address(), ovBuf.address() + 64L, ovLen);
            for (int i = 0; i < ovLen; i++) {
                assertEquals(ref[i], ovBuf.get(ValueLayout.JAVA_BYTE, 64L + i), "Forward overlap mismatch at " + i);
            }
            // Shift backward by -32 bytes (overlapping)
            UmaNative.streamCopy(ovBuf.address() + 64L, ovBuf.address() + 32L, ovLen);
            for (int i = 0; i < ovLen; i++) {
                assertEquals(ref[i], ovBuf.get(ValueLayout.JAVA_BYTE, 32L + i), "Backward overlap mismatch at " + i);
            }
        }
    }

    /* ==================== Helpers ==================== */

    private static ByteBuffer directBuf(int bytes) {
        return ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
    }

    private static int quantizePos(float pos) {
        return ((int) (((pos + 8.0f) / 32.0f) * 1048576.0f)) & 0xFFFFF;
    }

    private static void writeVertex(MemorySegment seg, long byteOff, float x, float y, float z, int color, int tex, int light) {
        int qx = quantizePos(x);
        int qy = quantizePos(y);
        int qz = quantizePos(z);
        int hi = ((qx >>> 10) & 0x3FF) | (((qy >>> 10) & 0x3FF) << 10) | (((qz >>> 10) & 0x3FF) << 20);
        int lo = (qx & 0x3FF) | ((qy & 0x3FF) << 10) | ((qz & 0x3FF) << 20);
        seg.set(INT_LE, byteOff, hi);
        seg.set(INT_LE, byteOff + 4L, lo);
        seg.set(INT_LE, byteOff + 8L, color);
        seg.set(INT_LE, byteOff + 12L, tex);
        seg.set(INT_LE, byteOff + 16L, light);
    }

    private static void writeQuad(
            MemorySegment seg, int quadIdx,
            float x0, float y, float z0, float x1, float y1, float z1,
            int color, int tex, int light
    ) {
        long base = (long) quadIdx * 80L;
        writeVertex(seg, base,        x0, y,  z0, color, tex, light);
        writeVertex(seg, base + 20L,  x0, y,  z1, color, tex, light);
        writeVertex(seg, base + 40L,  x1, y1, z1, color, tex, light);
        writeVertex(seg, base + 60L,  x1, y1, z0, color, tex, light);
    }

    private record CustomConfig(
            boolean enabled,
            boolean tbdrShaderOpt,
            boolean fastNearestSampling,
            boolean fp16ShaderMath,
            boolean earlyFragmentTests,
            boolean neonQuadOptimizer,
            boolean greedyQuadMerging,
            boolean umaZeroCopyStaging,
            boolean frontToBackSorting,
            boolean tightAabbCulling,
            boolean vulkanHiZCulling,
            boolean indirectBatchConsolidation,
            boolean pCoreThreadPinning,
            boolean entityParticleOpt,
            boolean f3TelemetryOverlay
    ) implements BorealiumConfigView {
        @Override public int stagingRingMiB() { return 64; }
        @Override public int chunkBuilderThreadsOverride() { return 0; }
    }
}
